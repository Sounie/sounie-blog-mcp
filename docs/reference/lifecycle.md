# Lifecycle of the `blog-mcp` server

How the running process starts, serves, runs its background job, and stops. This is the reference for
how the system *behaves*; the acceptance criteria stay in [`docs/domain/app.md`](../domain/app.md)
(3.4, 3.10 and 3.11; AC-APP-10, 12, 48, 50 and 55 to 73; ADRs 0012 and 0013), and the plan that changes it is
[`docs/plans/server-robustness.md`](../plans/server-robustness.md).

**How to read this document.** The main text describes the **target** lifecycle, once phases 1, 2, 3 and
6 of the plan are implemented. Where today's code differs, a marked note says so:

> **Current behaviour (until phase N):** what the code does today, and the defect.

Each phase's PR removes the notes it resolves. Any change to startup, the job, threads or exit behaviour
updates this document in the same PR (`CLAUDE.md`, definition of done). The diagrams are the source for
any exported image (e.g. `docs/blog/diagrams/lifecycle.*`); never edit an export by hand.

Terms follow the glossaries in [`app.md`](../domain/app.md) section 2, [`catalog.md`](../domain/catalog.md)
and [`search.md`](../domain/search.md).

## 1. Overview

- `blog-mcp` is a stdio MCP server, started by one MCP client (Claude Code) as a child process. Only one
  agent uses it at a time (plan, fixed decisions).
- It serves tool calls (`search_posts`, `get_post`, and `find_posts_like_image` for image-capable
  providers) from the persisted catalog and vector index, from the moment it starts.
- One background thread runs the **sync-and-reconcile job**: at startup, then with a fixed delay of the
  **sync interval**, and (target) when a search requests a **refresh**.
- The session ends when the client can no longer be served: stdin closes, the stdin reader stops for any
  other reason, a signal arrives, the parent process dies, or (phase 2) a **fatal error** leaves the JVM
  unreliable. The server then stops **between units of work**, closes, drains the embedder and exits,
  following the MCP stdio lifecycle.

**Protocol basis.** MCP specification 2026-07-28, stdio transport
(<https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/stdio>), as reported by the
researcher on 2026-12-02 (plan, phase 1):
- "Servers SHOULD exit promptly when their standard input is closed or reads return end-of-file. This is
  the primary graceful-shutdown signal and the only portable one."
- "The server MAY initiate shutdown by closing its output stream to the client and exiting."
- "If the server process exits unexpectedly, the client SHOULD restart it."
- The client's shutdown sequence is: close stdin, wait, SIGTERM, then SIGKILL.
- Since 2025-11-25 each line is exactly one JSON-RPC message, and batches are not allowed.

The JVM runs shutdown hooks on SIGTERM and SIGINT, not on SIGKILL (common knowledge; no primary source
names the signals).

## 2. Process states

```mermaid
stateDiagram-v2
    [*] --> Starting: client launches the jar
    Starting --> Exited: bad configuration, data directory or provider, status 1
    Starting --> Serving: server started, job scheduled
    Serving --> Stopping: stdin EOF, reader stopped, read error, SIGTERM or SIGINT, parent died, fatal error
    Stopping --> Exited: job stopped, server closed, embedder drained
    Serving --> Exited: SIGKILL, no shutdown sequence
    Stopping --> Exited: SIGKILL
    Exited --> [*]
```

| State | Entered when | What runs | Leaves with |
|---|---|---|---|
| **Starting** | The client launches the jar; `Main.main` begins. | The startup sequence (section 4), on `main`. Nothing is on stdout yet. | **Serving**, or **Exited** with status 1 on a configuration, data-directory or provider failure. |
| **Serving** | The MCP server is started and the job is scheduled. | Tool calls on SDK threads; the job on `sync-and-reconcile`; `main` waits for the end of the session; the parent watch. | **Stopping**, on any shutdown trigger (section 7). |
| **Stopping** | The first shutdown trigger. Later triggers join the same sequence; it runs once. | The shutdown sequence (section 7): no new work, the job stops at its next unit boundary, the server closes, the embedder drains. Every wait is bounded. | **Exited**. |
| **Exited** | The JVM ends. | Nothing. Leftover `*.tmp` files are swept at the next start, and the next startup reconcile picks up unfinished indexing. | Exit status (below). |

**Exit status (settled in phase 1, ADR 0012).** The rule: non-zero means "the client may still be there and should
restart me". Each `ExitTrigger` owns its status (app.md 3.10).

| How the session ended | Trigger | Status | Why |
|---|---|---|---|
| Startup failed (configuration, data directory, provider) | none | 1 | Unchanged. No server was started. |
| stdin reached end of file | `INPUT_CLOSED` | 0 | The spec's primary graceful-shutdown signal. |
| The parent process died | `PARENT_GONE` | 0 | The client has gone; there is no one left to restart it. |
| A read from stdin failed | `INPUT_FAILED` | 74 (`EX_IOERR`) | An unexpected exit, so the client's restart clause applies. |
| The SDK's session closed without end of file or a read error (bad or oversized line, any other close) | `READER_STOPPED` | 76 (`EX_PROTOCOL`) | Same. |
| A fatal error (a `VirtualMachineError`, e.g. `OutOfMemoryError`) in a job step or a tool call (phase 2, section 8) | `FATAL_ERROR` | 70 (`EX_SOFTWARE`) | Same: a fresh JVM can serve again. |
| SIGTERM or SIGINT | `SIGNALLED` | the JVM's: 143 or 130 | The client asked for it and restarts nothing. Status 0 is not pursued: it would need `Runtime.halt` (skipping the other hooks, including the Gemma2 model directory's `deleteOnExit`) or the unsupported `sun.misc.Signal`. |
| SIGKILL | none | set by the OS | No hook runs. |

## 3. Threads and owners

| Thread | Daemon | Started by | Stopped by | Runs |
|---|---|---|---|---|
| `main` | no | The JVM. | Itself: it runs (or joins) the shutdown sequence, then leaves with the trigger's status (`System.exit`, except after a signal, when the JVM is already exiting). | The startup sequence, then waits for the **end of the session** (`SessionEnd.await`): whichever trigger comes first (section 7). |
| MCP SDK reader and writer | Irrelevant: nothing relies on them to keep the JVM alive (app.md R-1) | The SDK, when `BlogMcpServer.start` builds the server on `StdioServerTransportProvider`. | The SDK: every exit from the reader loop (end of file, a bad or oversized line, an `IOException`) runs `session.close()`, which `BlogMcpServer` reports as the session closing. Also `closeGracefully()` in the shutdown sequence. | Reading JSON-RPC lines from the watched stdin, writing replies to the guarded stdout, dispatching tool calls. |
| `sync-and-reconcile` | yes | `Wiring.schedule` through `ExecutorJobTimer.runNowThenEvery` (one-thread scheduled executor). | The shutdown sequence: `StopRequest.request()`, then `ExecutorJobTimer.awaitStopped(10 s)` (`shutdown()`, never an interrupt, then `awaitTermination`) (section 6). | The job (section 5): every step, every post's indexing (the bus is synchronous), and every refresh. Runs never overlap. |
| Embedding worker pool `onnx-embedding-N` | yes | `OnnxEmbedder` (onnx provider only), on first use; one per processor, idle workers time out after 1 s. | `OnnxEmbedder.shutDown`: after the gate is shut, the pool is stopped (queued segments dropped) and awaited within the same wait. | LangChain4j `embedAll` segments inside ONNX Runtime. The `gemma2` provider runs inference on the calling thread; `gemma2-server` calls LM Studio over HTTP on the calling thread. |
| Shutdown hook (`ShutdownHook`) | n/a (a hook) | Registered by `Main` after the shutdown sequence is built and before the server starts, so a signal can't miss it; started by the JVM on `System.exit`, SIGTERM or SIGINT. | Returns when the shutdown sequence has finished (at most 20 s). | Reports `SIGNALLED` (ignored if the session already ended), then runs or joins the shutdown sequence. After our own `System.exit` the sequence is already done, so it returns at once. |
| Parent watch (`ParentWatch`) | n/a (a JDK callback) | `Main`, during startup. | Ends with the process. | Reports `PARENT_GONE` through `onExit()` on the handle from `ProcessHandle.current().parent()`, taken once at startup. Proved on macOS and Linux by AC-APP-61, so there is no fallback. With no parent at startup, one stderr line and no watch. |

## 4. Startup sequence

All on `main`, in order. Step 1 runs in `Main.main`, the rest in `Main.serveUntilSessionEnd`:

1. **Guard stdout.** `StdoutGuard.install()` captures the real stdout for the transport and points
   `System.out` at stderr.
2. **Resolve paths.** `AppPaths.resolve`: the config file and the data directory.
3. **Load configuration.** `JsonFileSiteDirectory.load()`: the sites and the sync interval. A missing or
   invalid file prints one message on stderr and exits with status 1.
4. **Create the data directory.** On failure: one message, status 1.
5. **Discover the provider.** `EmbeddingProviderDiscovery`: exactly one on the classpath, or startup
   fails with status 1 (an uncaught exception, so stderr shows a stack trace).
6. **Assemble the wiring.** `Main` creates the `SessionEnd`, the `StopRequest` and (phase 2) the
   **error escalation** over the session end (`ErrorSeverity.escalationTo(session)`, section 8).
   `Wiring.assemble` opens the file repositories, which sweep `*.tmp` files and **quarantine** unreadable
   files as `*.corrupt` (giving `StorageHealth`). It opens the vector index for the provider's profile, and
   builds the use cases, the event bus with `CatalogEventListener`, and the job, whose steps consult the
   `StopRequest` and hand any `Error` they contain to the escalation. The tools get the same escalation.
7. **Register the shutdown hook.** `ShutdownSequence` is built over the stop request, the timer, the
   server's `close` (a no-op until step 8 has started the server) and `ShutdownDrain`; `ShutdownHook` runs
   it on SIGTERM or SIGINT. It is registered **before** the server starts, so a client that signals as
   soon as `initialize` is answered still gets the shutdown sequence (AC-APP-60).
8. **Start the server.** `BlogMcpServer.start` on the watched stdin (`EndOfInputWatch`, reporting to the
   session end) and the guarded stdout, with the tools the provider supports, and a callback that reports
   `READER_STOPPED` when the SDK's session closes. From here tool calls are answered from the persisted
   data.
9. **Start the parent watch** on `ProcessHandle.current().parent()`, or write one stderr line if there is no
   parent.
10. **Schedule the job.** `JobTimer.runNowThenEvery(syncInterval, job)`: the startup run begins at once.
11. **Wait** for the end of the session (`SessionEnd.await`, section 7), run the shutdown sequence, then
    leave with the trigger's status. (The trigger's description was already written by the thread that
    reported it, through `SessionEnd.whenEnded`, registered when the session end was created in step 6.)

The server enters **Serving** at step 8; a tool call may arrive before the startup run has done anything.
A trigger reported before step 11 (for example, a bad line before the job is scheduled) is recorded and
handled when `main` reaches the wait. A signal between steps 7 and 10 runs the sequence at once; `main`'s
later scheduling of the job is then refused by the shut-down timer, which `main` reports as an uncaught
exception while the JVM is already exiting with the signal's status.

## 5. The sync-and-reconcile job

One `SyncAndReconcile` on the single `sync-and-reconcile` thread. Each run's steps are chosen once:

| Run | Steps | When |
|---|---|---|
| **Startup run** | startup reconcile (`ReconcileIndex.run`), sync in `StorageHealth.startupSyncMode()` (`SyncAllSites.run`), reconcile | Once, at once after the server starts. |
| **Scheduled run** | sync `INCREMENTAL` (upgraded per site to `RECONCILE` when due), reconcile | Every sync interval (`syncEveryHours`, default 24), as a **fixed delay** from the end of the previous run. |
| **Refresh** (target, phase 6) | incremental sync and index, **timeboxed** (whether it bypasses the per-site `RECONCILE` upgrade in `SyncAllSites.modeFor` is open; section 10) | When a search requests one (below). |

Each step is isolated: a failed step (a `RuntimeException` or an `Error`) is logged on stderr and the
next step, and later runs, still happen. The one exception is a fatal error, which ends the session
(section 8). Indexing happens inside the sync, on the same thread: the catalog saves a post, publishes
its integration event on the synchronous `InProcessEventBus`, and `CatalogEventListener` applies the
index change through `IndexPost` before the sync moves on.

### 5.1 Units of work: the safe stopping points

A stop request (shutdown, or a refresh's timebox running out) is honoured **between** units, never inside
one. Nothing is left half-written either way, because every save is an atomic file write.

| Step | Unit | What one unit does |
|---|---|---|
| Sync | **a page** | Fetch one source page. A page fetch writes nothing. |
| Sync | **a post** (one entry of a page, or one withdrawal) | Save the post to the catalog, publish its event, and index it: chunk, embed (passages, and images for an image-capable provider) and save its index entry. |
| Reconcile | **a post** (one index decision) | Add, re-embed, refresh metadata, exclude or remove one entry, and save it. |

- A stopped sync behaves like a `PARTIAL` one. The checkpoint moves only where
  `ChangeOrder.afterPageHandled` allows it (oldest-first sources, after each fully handled page); it never
  moves for a partially handled page, `afterLastPage` never runs, and in `RECONCILE` mode neither the
  withdrawal of unlisted posts nor `markReconciled` happens.
- A stopped reconcile releases the index write lock it holds for the run. The posts it did not reach are
  picked up by the next reconcile; the next session's startup reconcile always runs first.
- Work not yet started is left for the next refresh, scheduled run or start. Nothing is queued across
  restarts.

### 5.2 Search-triggered refresh (target, phase 6)

- `search_posts` and `find_posts_like_image` answer at once from the current index, then **request** a
  refresh on the job thread. The search never waits for it; a follow-up search sees whatever it indexed.
- **Coalescing:** at most one refresh is pending, and none starts within the **minimum refresh interval**
  of the last one.
- **Timebox:** a refresh stops at the next unit boundary once its budget is spent (5.1). Unfinished work is
  left for the next refresh or the scheduled reconcile. The budget is sized so a refresh has usually
  finished before a follow-up search arrives.
- Scheduled runs are not timeboxed, and keep their fixed delay. A refresh never overlaps a run, because
  both use the one job thread.
- `get_post` does not trigger a refresh (proposed; section 10).

> **Current behaviour (until phase 6):** searches trigger nothing. A newly published post appears only
> at the next scheduled run or after a restart.

### 5.3 Model lock priority (target, phase 6)

Searches and indexing share the provider's model lock. **A waiting query is served before the next
indexing model call**, in scheduled runs and refreshes alike. A query therefore waits for at most one
model call, not a whole post: for `gemma2`, one passage or image; for `onnx` and `gemma2-server`, one
post's batch until open decision 6 is settled. Either a fair `ModelGate` or query priority
satisfies the rule. Once the embedder is drained (section 7), every call is refused, queries included.

> **Current behaviour (until phase 6):** the lock is not fair. In the in-process `gemma2` provider,
> indexing can take the lock back each time it releases it, so a waiting search is held for up to a whole
> post (2 s measured).

## 6. Clean stop of the job

"Clean" means the **post in flight** finishes, not the whole run (owner decision, 2026-12-02). A full
`gemma2` reconcile can take many minutes, and the spec expects a prompt exit before SIGTERM and SIGKILL.

1. No new run, refresh, page or post starts.
2. The unit in flight finishes: the post is embedded and saved to the catalog and the index.
3. The job thread reports that it has stopped.
4. The wait for steps 2 and 3 is **bounded at 10 s**. If the bound passes, one stderr line says so and the
   shutdown continues; atomic writes mean nothing is half-written, and a leftover `*.tmp` is swept at the
   next start.

The job is **never interrupted**: an interrupt can abort a file write half-way, which is what this stop
avoids. A page fetch in flight is awaited within the same bound; it writes nothing, so if the bound passes
the process exits around it (phase 3 bounds the fetch itself).

Phase 1 builds this stop-between-units mechanism once (app.md 3.10, ADR 0012). It is one port per context,
`catalog.application.SyncStop` and `search.application.ReconcileStop`, both implemented by the app's
`StopRequest`. The job's steps, `SyncAllSites`, `SyncRun` and `ReconcileIndex` consult it at each unit
boundary, each loop ending with `takeWhile(unit -> !stop.stopRequested())`. A stopped sync reports
`STOPPED`; every configured site still gets a report. A stop during the withdrawal of a removed site's
posts leaves the rest for the next run, which finds the site still removed. Phase 6's refresh timebox
reuses the ports.

`ExecutorJobTimer.close()` also uses `shutdown()`, so no path through the timer interrupts a run.

## 7. Shutdown

### 7.1 Triggers

Any of these ends **Serving**. Each detector reports an `ExitTrigger` to `SessionEnd`; the first one wins
and later ones change nothing. One JVM hazard remains: a signal arriving while `main` runs the sequence
starts JVM shutdown, so `main`'s later `System.exit` blocks and the status comes from the signal (see 7.2).
The winning trigger writes one stderr line with its description. The thread that reports it writes the
line (`SessionEnd.whenEnded`) before its report returns, so the shutdown hook announces a signal before it
runs the sequence, even if the JVM halts before `main` wakes.

| Trigger | Detected by | Status |
|---|---|---|
| stdin reaches end of file (`INPUT_CLOSED`) | The watched stdin (`EndOfInputWatch`) | 0 |
| A read from stdin fails with an `IOException` (`INPUT_FAILED`) | The watched stdin, which reports it and rethrows it to the SDK unchanged | 74 |
| The SDK's session closes for any other reason (`READER_STOPPED`): a bad line (blank, non-JSON, `{"hello":1}`, a batch `[]`), a line over 16 MB, or any other close | `BlogMcpServer` observes the session transport closing through `SessionCloseWatch`, a decorator of the SDK's transport provider that wraps each session transport (the SDK exposes no close callback; proved against the real SDK by AC-APP-58; app.md 3.10). On end of file or a read error, the watched stdin reports first, so the more precise trigger wins. | 76 |
| SIGTERM or SIGINT (`SIGNALLED`) | The JVM shutdown hook | the JVM's (143 or 130) |
| The parent process dies, with stdin still open (`PARENT_GONE`) | The parent watch | 0 |
| A fatal error (a `VirtualMachineError`) in a job step or a tool call (`FATAL_ERROR`, phase 2) | The error escalation (`ErrorSeverity`), fed by `SyncAndReconcile`'s step isolation and by `ToolFailures` (section 8) | 70 |

Ending the session on a dead reader is the spec's **server-initiated shutdown** ("The server MAY initiate
shutdown by closing its output stream to the client and exiting."); the non-zero status lets the client's restart clause apply.

`EndOfInputWatch` treats a zero-length read as no read at all (it answers 0 without reading), so a stream
that answers -1 to it cannot be mistaken for end of file.

### 7.2 Sequence

```mermaid
sequenceDiagram
    participant C as MCP client
    participant Q as Shutdown sequence (main or hook)
    participant J as sync-and-reconcile job
    participant S as MCP server
    participant E as Embedding provider
    C->>Q: closes stdin (or another trigger)
    Q->>J: no new work, stop at the next unit boundary
    J->>J: finish the post in flight and save it
    J-->>Q: stopped (or the bound passed, logged)
    Q->>S: closeGracefully() (at most 2 s)
    Q->>E: shutDown(5 s)
    E-->>Q: DRAINED (or TIMED_OUT, logged)
    Q-->>C: process exits with the trigger's status
```

1. **Stop accepting work:** no new job run, refresh, page or post (`StopRequest.request()`).
2. **Let the job reach its boundary** and report that it has stopped (section 6), within 10 s.
3. **Close the server** (`BlogMcpServer.close`, i.e. `closeGracefully()`), within 2 s; past that, one stderr line and an
   immediate close.
4. **Drain the embedder:** `ShutdownDrain` calls `EmbeddingProvider.shutDown(MAX_WAIT)` (5 s). In the
   in-process providers `ModelGate` refuses new calls first, then waits for the running one, so no thread
   is inside ONNX Runtime when the JVM unloads native libraries. `TIMED_OUT` gives one stderr line and the
   exit continues (AC-APP-48).
5. **Exit** with the trigger's status (`ExitTrigger.leave`).

`ShutdownSequence` runs **once per process**. Whichever thread calls it first runs it: `main` for every
trigger, or the shutdown hook if a signal gets there first. A later caller waits for it to finish, at most
20 s. After our own `System.exit` the hook finds the sequence done and returns at once. The bounded waits
add up to about 17 s, which may exceed the client's wait between closing stdin and SIGTERM (Claude Code's
is unverified). That is acceptable: SIGTERM joins the sequence already running, and SIGKILL ends the
process with no hook, losing at most the post in flight (data stays consistent through atomic writes).

**JVM hazard.** If a signal arrives while `main` is running the sequence, the JVM begins its own shutdown:
`main`'s later `System.exit` blocks, and the exit status comes from the signal. The shutdown hook therefore
waits only for the sequence (job, server and drain), never for `main`'s exit, or the JVM would deadlock
until SIGKILL. `SIGNALLED.leave` calls nothing for the same reason.

## 8. Error containment

Errors are contained in exactly two places, the two that run work on our behalf: the job's step isolation
(`SyncAndReconcile`) and the tool path (`ToolFailures`). Both catch `RuntimeException` and `Error`, and
hand whatever they catch to the **error escalation** before logging it. The escalation asks
`ErrorSeverity` whether it is fatal; only a fatal error has any effect there (app.md 3.11, ADR 0013).

**Fatal-error policy (settled in phase 2, ADR 0013).** The JDK's own classification decides:
- **Fatal: any `VirtualMachineError`** (`OutOfMemoryError`, `StackOverflowError`, `InternalError`,
  `UnknownError`). Its Javadoc says the JVM "is broken or has run out of resources necessary for it to
  continue operating". After one, locks and half-updated state elsewhere in the JVM can't be trusted, so the
  escalation reports `FATAL_ERROR`. The session ends through the normal shutdown sequence (section 7): the
  post in flight is saved if the JVM still can, and the process exits with status 70 so the client's restart
  clause gives a fresh JVM.
- **Contained: every other `Error`** (`LinkageError` and its subclasses such as `NoClassDefFoundError`,
  `UnsatisfiedLinkError` and `ExceptionInInitializerError`; `AssertionError`), and every
  `RuntimeException`. These come from one code path, not from the JVM itself, and they recur
  deterministically, so a restart wouldn't fix them; it would only stop the tools that still work. They
  are logged; the next step, run or call tries again or reports it.
- **Only the thrown type counts**, not its causes. A `RuntimeException` wrapping an `OutOfMemoryError` is
  contained.

| Where | Target |
|---|---|
| A job step (sync or reconcile) throws a `RuntimeException` | Logged as one stderr line; the next step and later runs still happen. One site's failure is its own `SyncReport`; one post's indexing failure is logged and repaired by the next reconcile. |
| A job step throws a contained `Error` (e.g. `NoClassDefFoundError`) | Logged as one stderr line naming the step and the error, exactly like a `RuntimeException`. The rest of that step is skipped (an `Error` passes through the per-site and per-post isolation, which catch only `RuntimeException`); the next step and later runs still happen. |
| A job step throws a fatal error (e.g. `OutOfMemoryError`) | Escalated, then logged the same way: the session ends with `FATAL_ERROR` and the shutdown sequence runs. The next step may still start before `main` requests the stop; it then stops at its first unit boundary (section 6). |
| A tool handler throws a `RuntimeException` | `ToolFailures` turns it into a tool error (`isError = true`); the next call is answered (AC-APP-6). |
| A tool handler throws a contained `Error` | The generic tool error, with the stack trace on stderr, as for an unexpected `RuntimeException`; the next call is answered. |
| A tool handler throws a fatal error | The error is escalated, logged with its stack trace, and the same generic tool error is returned to the SDK as the reply. The shutdown sequence closes the server **gracefully** (`closeGracefully()`, section 7.2), and AC-APP-73 proves the reply is still written before the stream closes. The client sees a tool error, then the server exiting with status 70. |
| A model call fails, including a `LinkageError` while loading the native model | `ModelGate` turns it into `EmbedderUnavailable` naming the model (unchanged). A fatal error inside a model call is not converted; it reaches the job or the tool path above. |
| An `Error` on any other thread (the SDK's reader or writer, an `onnx-embedding-N` worker) | Out of scope: the JDK's default handling. A reader thread that dies still closes the session (`READER_STOPPED`). |

Both paths **escalate before they log**, so a second `OutOfMemoryError` while writing the log line can't
prevent the exit. Residual risk: if that second error escapes the job's catch, the scheduled task is
cancelled as before phase 2, but the session end is already recorded and the process still exits.

> **Current behaviour (until phase 2):** `SyncAndReconcile.isolated` catches only `RuntimeException`. An
> `Error` escapes into `scheduleWithFixedDelay`, which silently cancels every later run: no more syncs
> this session, with no log line. `ToolFailures.guard` also catches only `RuntimeException`, so an `Error`
> in a tool handler escapes to the SDK and the client may never get a reply.

## 9. Failure modes

| Failure | Target handling | Current handling | Phase |
|---|---|---|---|
| A bad input line (blank, non-JSON, batch, over 16 MB) | The SDK closes the session, which ends it (`READER_STOPPED`); shutdown sequence; status 76; the client restarts the server. | As target. | 1 |
| A stdin read error | As a bad line, but `INPUT_FAILED`, status 74. | As target. | 1 |
| stdin closed (normal end) | Shutdown sequence, post in flight saved, status 0. | As target. | 1 |
| SIGTERM or SIGINT | Shutdown sequence (run or joined by the hook), post in flight saved, the JVM's signal status (143 or 130). | As target. | 1 |
| SIGKILL | No hook. Atomic writes, `.tmp` swept at next start, startup reconcile resumes indexing. | Same. | none |
| The parent process vanished, stdin still open | The parent watch triggers the shutdown sequence; status 0. | As target. | 1 |
| The job does not reach a unit boundary within 10 s (e.g. a long model call or a stalled fetch) | One stderr line, then the shutdown continues; nothing half-written. | As target. | 1 |
| A model call outlasts the 5 s drain | `TIMED_OUT` logged, exit continues; a residual native-crash risk remains. | Same. | none |
| A contained `Error` (e.g. `LinkageError`) in a job step | Logged; the next step and later runs still happen. | Escapes; the schedule is silently cancelled. | 2 |
| A fatal error (`VirtualMachineError`) in a job step | Logged; `FATAL_ERROR`, shutdown sequence, status 70; the client restarts the server. | Escapes; the schedule is silently cancelled. | 2 |
| A contained `Error` in a tool handler | Generic tool-error reply; the next call is answered. | Escapes to the SDK; the client may wait for a reply. | 2 |
| A fatal error in a tool handler | Generic tool-error reply, then `FATAL_ERROR`, shutdown sequence, status 70. | Escapes to the SDK; the client may wait for a reply. | 2 |
| An HTTP stall while syncing (slow or trickling body) | A per-attempt timeout covers the whole response, body included; caps on response size and page count. | `JsonHttp`'s 30 s request timeout stops once headers arrive; a trickling body can hold the only job thread indefinitely, delaying every later run. | 3 |
| A transient source failure (timeout, connection reset, 5xx) | Bounded retry with backoff; exhausted retries are `SourceUnavailable`, so the run is `PARTIAL` and nothing is withdrawn. | One attempt; `SourceUnavailable` gives `FAILED` or `PARTIAL`. | 3 |
| A search waits behind indexing | Waits for at most one model call. | Up to a whole post with in-process `gemma2` (non-fair lock). | 6 |
| A newly published post | A search requests a refresh; a follow-up search finds it. | Appears at the next scheduled run or restart. | 6 |

## 10. Open decisions

| Decision | Owner | Notes |
|---|---|---|
| Refresh timebox length | Owner, phase 6 | "A few seconds?" Sized so a refresh has usually finished before a follow-up search. |
| Minimum interval between refreshes | Owner, phase 6 | "Minutes?" Also: does a scheduled run count as the last refresh? |
| Does a refresh index images, or leave them to the scheduled run? | Owner, phase 6 | |
| Does a refresh end with a reconcile, or only sync incrementally? | Owner, phase 6 | The plan says "incremental sync and index". |
| Does a refresh bypass the `RECONCILE` upgrade? | Owner, phase 6 | `SyncAllSites.modeFor` upgrades `INCREMENTAL` to `RECONCILE` when a site's reconcile is due. Proposed: yes. Refreshes are incremental only, and reconcile stays on the scheduled run. |
| Does `get_post` trigger a refresh? | Owner, phase 6 | Proposed: no. |
| Does query priority need finer `onnx` model calls? | Owner, phase 6 | `OnnxEmbedder` makes one gate call per post's `embedAll`; `gemma2-server` uses its own `MODEL_LOCK`, not `ModelGate`. |

Settled in phase 1 (approved by the owner 2026-12-03; app.md 3.10, ADR 0012). The owner kept 74 and 76 distinct, ruled that
`PARENT_GONE` exits with 0, and chose one stop port per context (`SyncStop`, `ReconcileStop`) over a `shared` package, keeping
the ArchUnit rule that search's core may not see `shared`. Session-close detection is proved
by AC-APP-58 rather than researched. Note: Claude Code's wait between closing stdin and SIGTERM is unknown.

| Decision | Settled as | Reason |
|---|---|---|
| Exact exit codes | 0 for end of input and parent gone; 74 for a read error; 76 for the session closing otherwise; 1 for startup failure; after SIGTERM or SIGINT the JVM's own status (143 or 130), asserted by AC-APP-60. | Non-zero only when a client may still be waiting and should restart us. Status 0 after a signal is not pursued: it would need `Runtime.halt` (skipping the other hooks) or the unsupported `sun.misc.Signal`, and the client that sent the signal does not restart. |
| Wait bounds | Job 10 s, server close 2 s, drain 5 s (unchanged); about 17 s in total; a joining caller waits at most 20 s. The hook waits only for the sequence, never for `main`. | Long enough for one in-process `gemma2` post (about 2 s measured). If the client's patience is shorter, SIGTERM joins and SIGKILL loses at most the post in flight, never consistency. |
| Tool calls during **Stopping** | Answered from the current index until the server closes; no refusal logic. They trigger no refresh. | No code needed. The embedder drains only after the server closes. |
| A page fetch in flight at a stop | Awaited within the job bound, never interrupted; past the bound the process exits around it. | It writes nothing. Interrupting the job thread could abort a file write half-way. |
| Parent watch on macOS | `onExit()` on the parent handle captured once at startup, verified by a test that kills a real parent (AC-APP-61, macOS and Linux). No fallback unless the test fails. No parent at startup: one stderr line, no watch. | Documented JDK API only (owner, 2026-12-03). |

Settled in phase 2 (approved by the owner 2026-12-03; app.md 3.11, ADR 0013). The owner ruled that `StackOverflowError` is
fatal (Q-EC1) and that `FATAL_ERROR` exits with 70 (Q-EC2).

| Decision | Settled as | Reason |
|---|---|---|
| Should a fatal `Error` end the process? | Yes for a `VirtualMachineError` (`FATAL_ERROR`, shutdown sequence, status 70 `EX_SOFTWARE`); no for every other `Error`, which is logged and contained like a `RuntimeException`. Only the thrown type counts. The tool reply is still produced. | The JDK documents `VirtualMachineError` as "the JVM is broken or out of resources", so continuing risks a deaf or corrupt process, and phase 1's exit path plus the spec's restart clause give a fresh JVM cheaply. Other errors are deterministic in one code path: a restart would not fix them, and exiting would also take away the tools that still work. |
