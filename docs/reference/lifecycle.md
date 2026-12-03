# Lifecycle of the `blog-mcp` server

How the running process starts, serves, runs its background job, and stops. This is the reference for
how the system *behaves*; the acceptance criteria stay in [`docs/domain/app.md`](../domain/app.md)
(3.4, 3.10, 3.11 and 3.12; AC-APP-10, 12, 48, 50 and 55 to 81; ADRs 0012, 0013 and 0014), and the plan that changes it is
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
  **sync interval**, and when a search requests a **refresh**.
- The session ends when the client can no longer be served: stdin closes, the stdin reader stops for any
  other reason, a signal arrives, the parent process dies, or a **fatal error** leaves the JVM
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
| MCP SDK reader and writer | Irrelevant: nothing relies on them to keep the JVM alive (app.md R-1) | The SDK, when `BlogMcpServer.start` builds the server on `StdioServerTransportProvider`. | The SDK: every exit from the reader loop (end of file, a bad or oversized line, an `IOException`) runs `session.close()`, which `BlogMcpServer` reports as the session closing. Also `closeGracefully()` in the shutdown sequence. | Reading JSON-RPC lines from the watched stdin, writing replies to the guarded stdout, dispatching tool calls. A search call ends by making a refresh request (section 5.2), which only updates the refresh state and possibly hands one task to the job timer; it never waits for the job. |
| `sync-and-reconcile` | yes | `RefreshRequests.schedule` through `ExecutorJobTimer.runNowThenEvery` (one-thread scheduled executor); refreshes through `ExecutorJobTimer.runOnce` on the same executor. | The shutdown sequence: `StopRequest.request()`, then `ExecutorJobTimer.awaitStopped(10 s)` (`shutdown()`, never an interrupt, then `awaitTermination`) (section 6). | The job (section 5): every step, every post's indexing (the bus is synchronous), and every refresh. Runs never overlap. |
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
6. **Assemble the wiring.** `Main` creates the `SessionEnd`, the `StopRequest` and the
   **error escalation** over the session end (`ErrorSeverity.escalationTo(session)`, section 8).
   `Wiring.assemble`, given the stop request and the escalation, opens the file repositories, which sweep `*.tmp` files and **quarantine** unreadable
   files as `*.corrupt` (giving `StorageHealth`). It opens the vector index for the provider's profile, and
   builds the use cases, the event bus with `CatalogEventListener`, and the job, whose steps consult the
   `StopRequest` and hand whatever they catch to the escalation. `Main` then creates the
   `ExecutorJobTimer` and the **refresh requests** over the job, the timer and the adapters' clock
   (`wiring.refreshesOn(timer)`, section 5.2). The tools (`BlogMcpTools`, through `ToolFailures`) get the
   same escalation, and `refreshes::request` as their refresh request.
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
10. **Schedule the job.** `RefreshRequests.schedule(syncInterval)`, which calls
    `JobTimer.runNowThenEvery(syncInterval, …)` with the job wrapped so that each run first records its
    start in the refresh state: the startup run begins at once.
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
| **Refresh** (phase 6) | the refresh sync only (`SyncAllSites.refresh`: every site `INCREMENTAL`, never upgraded to `RECONCILE`), indexing through the usual events, images included; no reconcile; **timeboxed** at 5 s | When a search's request is accepted (5.2), as a one-off task on the same thread (`JobTimer.runOnce`). |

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
| Sync | **a page** | Fetch one source page: one or more HTTP requests, each with up to 3 attempts of at most 10 s (whole response, body included), 1 s and 2 s apart, and at most 16 MiB of body. No attempt or pause starts once a stop is requested. At most 50 pages per site per sync. A page fetch writes nothing. |
| Sync (reconcile mode) | **a withdrawal confirmation** | One `GET` for one unlisted post's own resource, with a page fetch's limits: up to 3 attempts of at most 10 s, 1 s and 2 s apart, at most 16 MiB, and no attempt or pause once a stop is requested. If the source answers 401, 403, 404 or 410, the post is withdrawn as one *post* unit. Any other answer keeps the post. At most 25 per site per sync, after a `COMPLETED` or `PARTIAL` listing. The pass ends at the first answer that couldn't be obtained (retries exhausted or stopped). |
| Sync | **a post** (one entry of a page, or one withdrawal) | Save the post to the catalog, publish its event, and index it: chunk, embed (passages, and images for an image-capable provider) and save its index entry. |
| Reconcile | **a post** (one index decision) | Add, re-embed, refresh metadata, exclude or remove one entry, and save it. |

Inside a page fetch, the stop is also consulted before every request attempt and every pause between attempts
(catalog.md 3.7). So after a stop a page fetch ends within the attempt or pause in flight (at most 10 s, or
2 s for a pause). If the page couldn't be read in full, the site reports `FAILED` (first page) or `PARTIAL`, not
`STOPPED`. That includes a page whose listing arrived but whose WordPress tag lookup the stop skipped.
The stop is also checked before each withdrawal confirmation. A stop during the confirmation pass ends it: posts
already confirmed gone stay withdrawn, the rest are kept, and the site keeps its listing's outcome.

- A stopped sync behaves like a `PARTIAL` one. The checkpoint moves only where
  `ChangeOrder.afterPageHandled` allows it (oldest-first sources, after each fully handled page); it never
  moves for a partially handled page, `afterLastPage` never runs, and in `RECONCILE` mode no withdrawal
  confirmation is made, no unlisted post is withdrawn, and `markReconciled` doesn't happen. A `PARTIAL`
  reconcile, unlike a stopped one, does confirm its unlisted posts (catalog.md 3.9).
- A stopped reconcile releases the index write lock it holds for the run. The posts it did not reach are
  picked up by the next reconcile; the next session's startup reconcile always runs first.
- Work not yet started is left for the next refresh, scheduled run or start. Nothing is queued across
  restarts.

### 5.2 Search-triggered refresh (phase 6)

(app.md 3.12, ADR 0014.)

- `search_posts` and `find_posts_like_image` answer from the current index, then **request** a refresh: after
  their outcome is computed, whatever it is (a tool error included). The request never blocks and never fails
  the call. The search never waits for the refresh; a follow-up search sees whatever it indexed.
- **Coalescing** (`RefreshState`, held by `RefreshRequests`): a request is accepted only if no refresh is
  **pending** and the **last run of any kind** (startup, scheduled or refresh) started at least the **minimum
  refresh interval, 5 minutes**, ago. Otherwise it is ignored, not deferred. An accepted request hands one task
  to the job timer (`runOnce`) and is pending until that task starts. The state is held in an
  `AtomicReference` and updated with the pure transitions, so of many concurrent requests exactly one hands
  the task over.
- **The task:** records that the refresh started (the state becomes idle from that instant), then runs
  `SyncAndReconcile.refresh` under a fresh timebox. `ExecutorJobTimer.runOnce` queues it on the job's
  single-thread executor (`execute`), behind anything already due; once the timer is stopping, the executor
  rejects it and it is dropped.
- **On the job thread:** the refresh waits for any run in progress, then runs; it never overlaps a run. A
  scheduled run that becomes due during a refresh waits for it (at most the budget plus one unit), and its next
  fixed delay still counts from its own end. A refresh already pending when a scheduled run starts still runs
  afterwards, and finds little to do.
- **Session start:** the startup run counts as the last run, so a search in the first 5 minutes requests
  nothing; that run is syncing anyway.
- **What runs:** the refresh sync only: every site `INCREMENTAL`, never upgraded to `RECONCILE`, and no
  reconcile. New and revised posts are indexed (images included) through the usual synchronous events.
- **Timebox** (`RefreshTimebox`, a `SyncStop`): **5 seconds** from the refresh's start, or the app's stop
  request, whichever comes first. The refresh stops at the next unit boundary (5.1): the post in flight
  finishes and is saved, and the site reports `STOPPED`. If the budget runs out during a page fetch that then
  can't be completed, the site reports `FAILED` or `PARTIAL` instead (5.1), which counts as a failed sync for
  logging. Unfinished work is left for the next refresh or the scheduled run. It can overrun by one unit: a post
  with its images, or the attempt or pause in flight of a page fetch (at most 10 s), since no retry or pause
  starts after the budget is spent (catalog.md 3.7).
- Scheduled runs are not timeboxed, and keep their fixed delay.
- **Logging:** quiet. A refresh writes a site's stderr line only when that site published, revised or withdrew a
  post, or its sync failed; a refresh that found nothing new writes nothing.
- **Shutdown:** a pending refresh does no work once the stop is requested; a refresh in progress stops at its
  next unit boundary like any run (section 6). Tool calls during **Stopping** still request, to no effect.
- `get_post` does not request a refresh.

### 5.3 Model lock priority (phase 6)

Searches and indexing share the provider's model gate. **A waiting query is served before the next
indexing model call**, in scheduled runs and refreshes alike. The gate is **fair** (`ModelGate` over
`new ReentrantLock(true)`): calls are served in the order they began waiting, and only the job thread
indexes, so when it releases the gate and asks again it queues behind any query already waiting. A query
therefore waits for at most the indexing call in progress (plus any earlier queries), never a whole post
of calls:
- `gemma2`: one passage or one image;
- `onnx`: one post's `embedAll` batch (one gate call per post, kept: ADR 0005's batching, and BGE-small is fast);
- `gemma2-server`: one post's batch request. It uses a `ModelGate` (one, shared by every instance) in place
  of its old `MODEL_LOCK`, and never shuts it (it holds no native state).

Indexing is never starved: a query that arrives after the job thread is already waiting goes after it. Once
the embedder is drained (section 7), every call is refused, queries included.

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
avoids. A page fetch in flight is awaited within the same bound. Once the stop is requested it makes no
further attempt and no pause, so it ends within the attempt in flight, at most 10 s (catalog.md 3.7). It
writes nothing, so if the bound is reached the process exits around it.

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
| A fatal error (a `VirtualMachineError`) in a job step or a tool call (`FATAL_ERROR`) | The error escalation (`ErrorSeverity`), fed by `SyncAndReconcile`'s step isolation and by `ToolFailures` (section 8) | 70 |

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
| A job step (sync, reconcile or, phase 6, refresh) throws a `RuntimeException` | Logged as one stderr line; the next step and later runs still happen. One site's failure is its own `SyncReport`; one post's indexing failure is logged and repaired by the next reconcile. |
| A job step throws a contained `Error` (e.g. `NoClassDefFoundError`) | Logged as one stderr line naming the step and the error, exactly like a `RuntimeException`. The rest of that step is skipped (an `Error` passes through the per-site and per-post isolation, which catch only `RuntimeException`); the next step and later runs still happen. |
| A job step throws a fatal error (e.g. `OutOfMemoryError`) | Escalated, then logged the same way: the session ends with `FATAL_ERROR` and the shutdown sequence runs. The next step may still start before `main` requests the stop; it then stops at its first unit boundary (section 6). |
| A tool handler throws a `RuntimeException` | `ToolFailures` turns it into a tool error (`isError = true`); the next call is answered (AC-APP-6). |
| A tool handler throws a contained `Error` | The generic tool error, with the stack trace on stderr, as for an unexpected `RuntimeException`; the next call is answered. |
| A tool handler throws a fatal error | The error is escalated, logged with its stack trace, and the same generic tool error is returned to the SDK as the reply. At the same time, the shutdown sequence closes the server **gracefully** (`closeGracefully()`, section 7.2). Nothing orders the reply before the close, so the reply is best effort (ADR 0013). The client sees either the tool error and then the server exiting with status 70, or just the exit. Either way nothing hangs (AC-APP-73). |
| A model call fails, including a `LinkageError` while loading the native model | `ModelGate` turns it into `EmbedderUnavailable` naming the model (unchanged). A fatal error inside a model call is not converted; it reaches the job or the tool path above. |
| An `Error` on any other thread (the SDK's reader or writer, an `onnx-embedding-N` worker) | Out of scope: the JDK's default handling. A reader thread that dies still closes the session (`READER_STOPPED`). |

Both paths **escalate before they log**, so a second `OutOfMemoryError` while writing the log line can't
prevent the exit. Residual risk: if that second error escapes the job's catch, the scheduled task is
cancelled (`scheduleWithFixedDelay` suppresses later runs once one throws), but the session end is
already recorded and the process still exits. The tool path has the same residual risk: a second error
inside `ToolFailures.unexpected` (printing the stack trace or building the reply) escapes `guard` to the
SDK, and that call may get no reply, but the session end is already recorded and the process exits with 70.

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
| A contained `Error` (e.g. `LinkageError`) in a job step | Logged; the next step and later runs still happen. | As target. | 2 |
| A fatal error (`VirtualMachineError`) in a job step | Logged; `FATAL_ERROR`, shutdown sequence, status 70; the client restarts the server. | As target. | 2 |
| A contained `Error` in a tool handler | Generic tool-error reply; the next call is answered. | As target. | 2 |
| A fatal error in a tool handler | Generic tool-error reply, then `FATAL_ERROR`, shutdown sequence, status 70. | As target. | 2 |
| An HTTP stall while syncing (slow or trickling body) | A per-attempt timeout of 10 s covers the whole response, body included (connect 5 s); the attempt is a transient failure and is retried; caps on response size (16 MiB) and page count (50). | As target. | 3 |
| A transient source failure (timeout, connection reset, 5xx) | Bounded retry with backoff: 3 attempts, 1 s and 2 s pauses; only transport failures and 5xx are retried, 408 and 429 are not; no pause or retry after a stop. Exhausted retries are `SourceUnavailable`, so the site's sync is `FAILED` or `PARTIAL` and only unlisted posts the source confirms gone (401, 403, 404 or 410) are withdrawn, at most 25 checked. | As target. | 3 |
| A response over 16 MiB | Cut off, not read in full, not retried; the site's sync is `FAILED` or `PARTIAL`, only unlisted posts the source confirms gone (401, 403, 404 or 410) are withdrawn, at most 25 checked. | As target. | 3 |
| A source that keeps reporting more pages | The sync stops after 50 pages as `PARTIAL`; only unlisted posts the source confirms gone (401, 403, 404 or 410) are withdrawn, at most 25 checked; an oldest-first source continues from its checkpoint next time. | As target. | 3 |
| A Blogger page shorter than 150 entries, or an empty one, while the reported total says more | A full listing keeps paging from the next start-index. An empty page before the total is `SourceUnavailable`, so the run is `PARTIAL`. Unlisted posts are withdrawn only when confirmed gone. | As target. | 4 |
| A search waits behind indexing | Waits for at most one model call. | As target. | 6 |
| A newly published post | A search requests a refresh; a follow-up search finds it. | As target. | 6 |

## 10. Open decisions

None open.

Settled in phase 4 (approved by the owner 2026-12-04; catalog.md 3.8 and 3.9, ADR 0016). The owner ruled that a withdrawn
post the source can confirm gone should leave the local index, that 401 and 403 mean the post should no longer be
searchable, and that the incremental listing is unchanged.

| Decision | Settled as | Reason |
|---|---|---|
| Withdrawing unlisted posts | Confirmed first, on every reconcile (`COMPLETED` or `PARTIAL`): **401, 403, 404 or 410** means gone, anything else keeps the post. | A listing that missed a live post (a short page, an offset shift) no longer withdraws it, and deletions are honoured even when a listing can't complete. |
| Confirmation bound | At most **25** per site per sync, in ascending post ID order. | Far above the deletions expected between daily reconciles; a partial reconcile adds seconds, not minutes. |
| End of the pass | The first answer that couldn't be obtained (retries exhausted, or stopped) ends it. | A failing source costs one extra retry chain (at most 33 s), not 25. |
| Full Blogger listing | Follows the reported total; an empty page before it is `SourceUnavailable`. | A short page no longer ends the listing early. |
| Incremental Blogger listing | Unchanged: a short or empty page ends it. | No withdrawal follows from it, and whether the total respects `updated-min` isn't documented. |

Settled in phase 3 (approved by the owner 2026-12-04; catalog.md 3.7, ADR 0015). The owner ruled that retries consult the
stop, that 408 and 429 are not retried ("Given time sensitivity of processing, retrying when rate limited is not sensible"),
and that reaching the page limit is `PARTIAL`.

| Decision | Settled as | Reason |
|---|---|---|
| Per-attempt timeout | **10 s** over the whole response, body included; connect **5 s**. | A trickling or endless body can no longer hold the job thread. |
| Retries | **3 attempts**, pauses **1 s and 2 s** (doubling, cap 4 s), no jitter. | One client, one request at a time; a blip or reset connection no longer fails a site's sync. |
| What is transient | Transport failures (timeout included) and 5xx only; **408 and 429 are not retried**. | Owner ruling: processing is time-sensitive, and the next run tries again. |
| Retries and the stop | The stop is consulted before every pause and every attempt. | After a stop a page fetch costs at most the attempt in flight (10 s), within the shutdown bound and the refresh timebox. |
| Response size limit | **16 MiB**; a larger body is cut off and not retried. | Bounds the buffer per response. |
| Page limit | **50 pages** per site per sync, giving `PARTIAL`. | A source that always reports another page is not followed for ever, and the sync is never falsely `COMPLETED`. |
| Per-site deadline | None. | Scheduled runs are independent of user requests; searches never wait on the job thread. |

Settled in phase 6 (approved by the owner 2026-12-03; app.md 3.12, ADR 0014). The owner ruled that the timebox and the interval
are constants, not settings; that requests inside the window are dropped, not deferred; that `gemma2-server` keeps one request per
post for now; and that refreshes log quietly.

| Decision | Settled as | Reason |
|---|---|---|
| Refresh timebox length | **5 s** from the refresh's start (`RefreshTimebox.BUDGET`), checked at unit boundaries, so it can overrun by one unit. | An incremental sync with nothing new is about one page fetch per site; one new `gemma2` post is about 2 s plus images. So 5 s rarely cuts a normal refresh, and it caps the job thread's contention with searches. |
| Minimum interval between refreshes | **5 minutes** from the start of the **last run of any kind** (startup, scheduled or refresh); a request inside it is **ignored, not deferred**; a request exactly at 5 minutes is accepted. | A burst of agent searches gets one refresh. A run that started less than 5 minutes ago has synced or is syncing. Dropping needs no delayed scheduling. |
| Does a scheduled run count as the last refresh? | Yes, as does the startup run. A refresh already pending when a scheduled run starts still runs after it. | Avoids duplicating a sync that just ran, without cancelling queued work. |
| Does a refresh index images? | Yes, as any sync does. | Excluding them needs a per-run switch inside indexing; search priority (5.3) already bounds a refresh's cost to a search at one model call. |
| Does a refresh end with a reconcile? | No: the refresh sync only. | A reconcile is a full pass and can't fit the budget; the untimed scheduled run keeps it. |
| Does a refresh bypass the `RECONCILE` upgrade? | Yes: `SyncAllSites.refresh` always uses `INCREMENTAL` (catalog AC-CAT-42). | Same reason. A site with no checkpoint gets a full listing without withdrawals. |
| Does `get_post` trigger a refresh? | No. | It reads a post the agent found by searching, and that search already requested one. |
| Query priority mechanism | A **fair** `ModelGate` (`new ReentrantLock(true)`), not an explicit query-first gate. `gemma2-server` uses a `ModelGate` in place of its `MODEL_LOCK`. | A documented JDK behaviour, no new caller API, and with one indexing thread it gives the same bound without starving indexing. |
| Does query priority need finer `onnx` (or `gemma2-server`) model calls? | No: a per-provider bound is accepted (one post's batch for both). | Keeps ADR 0005's batching and the server's batch request; BGE-small posts are fast. Revisit if a measured post takes over about 1 s. |
| Are the timebox and interval configurable? | No: constants. | Owner ruling; lean scope. |
| What does a refresh log? | Only a site's report that published, revised or withdrew a post, or failed (`FAILED`, `PARTIAL`); nothing for a refresh that found nothing new. Scheduled and startup runs log every site, as before. | Owner ruling: a refresh can run every 5 minutes during agent use, and a line per site each time would be noise. |

Settled in phase 1 (approved by the owner 2026-12-03; app.md 3.10, ADR 0012). The owner kept 74 and 76 distinct, ruled that
`PARENT_GONE` exits with 0, and chose one stop port per context (`SyncStop`, `ReconcileStop`) over a `shared` package, keeping
the ArchUnit rule that search's core may not see `shared`. Session-close detection is proved
by AC-APP-58 rather than researched. Note: Claude Code's wait between closing stdin and SIGTERM is unknown.

| Decision | Settled as | Reason |
|---|---|---|
| Exact exit codes | 0 for end of input and parent gone; 74 for a read error; 76 for the session closing otherwise; 1 for startup failure; after SIGTERM or SIGINT the JVM's own status (143 or 130), asserted by AC-APP-60. | Non-zero only when a client may still be waiting and should restart us. Status 0 after a signal is not pursued: it would need `Runtime.halt` (skipping the other hooks) or the unsupported `sun.misc.Signal`, and the client that sent the signal does not restart. |
| Wait bounds | Job 10 s, server close 2 s, drain 5 s (unchanged); about 17 s in total; a joining caller waits at most 20 s. The hook waits only for the sequence, never for `main`. | Long enough for one in-process `gemma2` post (about 2 s measured). If the client's patience is shorter, SIGTERM joins and SIGKILL loses at most the post in flight, never consistency. |
| Tool calls during **Stopping** | Answered from the current index until the server closes; no refusal logic. Their refresh requests start no refresh work (5.2). | No code needed. The embedder drains only after the server closes. |
| A page fetch in flight at a stop | Awaited within the job bound, never interrupted; past the bound the process exits around it. | It writes nothing. Interrupting the job thread could abort a file write half-way. |
| Parent watch on macOS | `onExit()` on the parent handle captured once at startup, verified by a test that kills a real parent (AC-APP-61, macOS and Linux). No fallback unless the test fails. No parent at startup: one stderr line, no watch. | Documented JDK API only (owner, 2026-12-03). |

Settled in phase 2 (approved by the owner 2026-12-03; app.md 3.11, ADR 0013). The owner ruled that `StackOverflowError` is
fatal (Q-EC1) and that `FATAL_ERROR` exits with 70 (Q-EC2).

| Decision | Settled as | Reason |
|---|---|---|
| Should a fatal `Error` end the process? | Yes for a `VirtualMachineError` (`FATAL_ERROR`, shutdown sequence, status 70 `EX_SOFTWARE`); no for every other `Error`, which is logged and contained like a `RuntimeException`. Only the thrown type counts. The tool reply is still produced. | The JDK documents `VirtualMachineError` as "the JVM is broken or out of resources", so continuing risks a deaf or corrupt process, and phase 1's exit path plus the spec's restart clause give a fresh JVM cheaply. Other errors are deterministic in one code path: a restart would not fix them, and exiting would also take away the tools that still work. |
