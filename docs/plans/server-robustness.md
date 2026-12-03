# Plan: server robustness after the December 2026 review

This is the living delivery plan for fixing the significant findings of the five-reviewer review of
`main` on 2026-12-02. It is the single source of truth for progress across sessions. Each phase's
PR updates the status table.

**Goals**
1. The server never stays alive without answering, and never outlives its client.
2. One failure (an `Error`, a slow site, a broken image) never silently stops syncing or leaves a
   tool call unanswered.
3. Keep scope lean: fix what the review proved, not every hypothetical.

## Status (update at the end of every phase)

| Phase | Branch | State | Notes |
|---|---|---|---|
| 0 Document the lifecycle | `feature/lifecycle-docs` | Merged (#41) | Docs only; target lifecycle with dated "current behaviour" notes that phases 1–3 remove |
| 1 Exit when the client is gone | `feature/server-lifecycle` | Merged (#42) | ADR 0012. The per-context stop ports `SyncStop`/`ReconcileStop` are reused by phase 6 |
| 2 Contain errors | `feature/contain-errors` | Merged (#44) | ADR 0013; fatal JVM errors exit with 70 |
| 3 Resilient sync HTTP | `feature/sync-http-resilience` | Merged (#46) | ADR 0015 |
| 4 Short Blogger page | `feature/blogger-short-page` | Merged (#48) | ADR 0016; unlisted posts are confirmed before withdrawal |
| 5 Settle unreachable images | `feature/settle-unreachable-images` | In progress | Minimal |
| 6 Fresh results without blocking searches | `feature/search-triggered-refresh` | Merged (#45) | Builds on phase 1's stop-between-units; recommended order 0 → 1 → 2 → 6 → 3 → 4 → 5 |

## What triggered this

Production, 2026-12-02:
- A `blog-mcp` process stopped answering tool calls but stayed alive. Its thread dump showed `main`
  parked in `EndOfInputWatch.awaitEnd`, no MCP SDK reader or writer thread, and an idle sync job.
- A `blog-mcp-gemma2` process had outlived its client session by about 20 days, with its stdin
  reader still blocked in `read`.

The lifecycle reviewer reproduced the first state against the real `mcp-core` 2.0.1
`StdioServerTransportProvider`. One undeserialisable line ends the SDK's reader loop without end of
file. Examples are a blank line, non-JSON, `{"hello":1}`, a JSON-RPC batch `[]`, a line over 16 MB,
or an `IOException`. The SDK then closes the session, but `EndOfInputWatch` only counts down on
`read() < 0`.

## Fixed decisions (owner, 2026-12-02; don't reopen without the owner)

- **Lifecycle is top priority.** Use well-established lifecycle patterns and the MCP protocol's own
  stdio lifecycle. Don't invent a bespoke one.
- **Only one agent uses MCP at a time.** No cross-process data-directory locking and no
  multi-client work.
- **Ignore older binaries.** Don't design for an old jar reading data written by a newer one.
- **Sync HTTP.** Use per-attempt timeouts with retry, rather than one long attempt that can stall
  the sync.
- **Short Blogger page.** Avoid the edge case where possible.
- **Unreachable images.** This is an edge case. Fix it minimally and don't go overboard.
- **Clean indexing on exit** means finishing the post in flight, not the whole run.
- **Parent-process watch is included.** Use `ProcessHandle.parent().onExit()`, falling back to
  polling if it proves unreliable on macOS.
- **Lifecycle doc rule.** `CLAUDE.md`'s definition of done requires `docs/reference/lifecycle.md`
  to be updated whenever startup, the job, threads or exit behaviour change. Phase 0 adds the rule.
- **Searches trigger index refreshes and never wait long on indexing.** This is phase 6. It
  overrides the deferral of `ModelGate` fairness, for the search-against-indexing case only.

## Out of scope (from the same review)

- Format-version skew in the catalog and index, and multi-process temp files and sweeps (storage
  findings 1 and 2).
- Broader concurrency work, such as several clients at once, stays deferred until stdio moves to
  HTTP (ADR 0010 decision 7). The exception is phase 6's search-before-indexing priority.
- A "no strong match" signal in search results. It's feasible (top score against the median), but
  it's a feature, not a fix. Raise it separately if wanted.
- Minor items: the hard-coded dimension table in `IndexFileLoader`, `.corrupt` pruning, `FileKey`
  length, and the `PassageTokenBudget` if-chain.

## Phase 0: document the lifecycle (`feature/lifecycle-docs`)

Set up one authoritative description of the system's lifecycle *before* changing it. Phases 1–3
then change the code and this document in the same PR.

- **Where.** `docs/reference/lifecycle.md`, linked from `docs/domain/app.md` and `README.md`.
  `app.md` keeps the acceptance criteria. The reference doc explains how the running system
  behaves.
- **Target first, then current (owner, 2026-12-02).** The document describes the lifecycle as it
  will be once phases 1–3 are implemented: the intended behaviour is the main text.
  - Wherever today's code differs, a marked note says so: `Current behaviour (until phase N): …`.
    Each such note names the defect and the phase that removes it.
  - Each phase's PR deletes its notes, so when the plan is done the document has none left and
    describes the code exactly.
  - Phase 0 therefore fixes the target lifecycle design: exit triggers, exit codes, the clean
    indexing stop and error containment. Phases 1–3 implement that design and don't reinvent it.
  - Any change to the target during a later phase updates this document first, in the same PR.
  - Target details still open go in an "Open decisions" list with their owner, for example
    phase 6's timebox length and minimum refresh interval.
  - Phase 6's search-triggered refresh and search-first priority are part of the target too.
- **Content.** Each section below covers both the target and the current behaviour.
  - **Process states:** starting, serving, stopping, exited. For each: what triggers entry, what
    runs, and the exit code.
  - **Threads and owners:**
    - `main`, which waits for the end of the session;
    - the MCP SDK's reader and writer;
    - the `sync-and-reconcile` job;
    - the embedding worker pool;
    - the shutdown hook.
    For each, who starts it, who stops it, and whether it is a daemon.
  - **Startup:** guard stdout, load configuration, assemble the wiring, quarantine, start the
    server, schedule the job.
  - **The job:** the first run (reconcile, sync, reconcile), later runs, and the fixed delay. Mark
    the units of work (a page, a post) that are safe stopping points.
  - **Shutdown triggers and sequence**, matched to the MCP stdio spec (stdin close, then SIGTERM,
    then SIGKILL; server-initiated exit; client restart). Include what happens to indexing that is
    in flight.
  - **Failure modes:** a bad input line, a read error, an `Error` in the job or a tool, an HTTP
    stall, a vanished parent. Each gets a table row with:
    - the target handling;
    - today's handling;
    - the phase that closes the gap.
- **Diagrams as source.** Use Mermaid in the Markdown: a state diagram for the process and a
  sequence diagram for shutdown. They render on GitHub and change visibly in a diff.
  - The diagrams show the target. Where today's flow differs, a second "current" diagram or an
    annotated edge is acceptable until the phase lands, then it's removed.
  - Blog images such as `docs/blog/diagrams/lifecycle.*` are exported from these diagrams, not
    edited by hand. Note that the untracked `lifecycle.png` there is not a diagram.
- **Definition of done for later phases.** Any PR that changes startup, the job, threads or exit
  behaviour updates `lifecycle.md` in the same PR. The reviewer checks this. Phase 0 adds the rule
  to `CLAUDE.md`'s definition of done (owner approved, 2026-12-02).
- **Process.** Docs only, so no red/green cycle. The `domain-modeler` drafts it from the code (the
  wiring, `Main`, `SyncAndReconcile`, `ExecutorJobTimer`, `ShutdownDrain`, `EndOfInputWatch`) and
  from the research facts in phase 1. The `code-reviewer` checks it against the code. The owner
  approves it, then it goes up as a PR.

## Phase 1: exit when the client is gone (`feature/server-lifecycle`)

Review findings: lifecycle 1 (blocking) and lifecycle 2.

- The process ends whenever the MCP session can no longer serve, not only at end of file on stdin:
  - the transport or session closes for any reason;
  - a read from stdin fails;
  - the client signals termination (SIGTERM or SIGINT), which already runs the shutdown hook;
  - the parent process dies (owner decision, following LSP's `processId` rule).
- The exit code distinguishes a normal end (stdin closed) from an abnormal one (the transport
  failed).
- **Indexing completes cleanly on every exit path (owner, 2026-12-02).**
  - The current behaviour falls short. `ExecutorJobTimer.close()` calls `shutdownNow()`, which
    interrupts the daemon `sync-and-reconcile` thread. `ShutdownDrain` shuts the model gate and
    waits at most 5 s for the running model call. Then `System.exit` ends the daemon thread
    wherever it is. A post that is embedded but not yet saved is lost. Atomic writes prevent a torn
    file but leave a `.tmp` behind, and the next reconcile redoes the work.
  - Target: on any exit trigger, stop *between* units of work.
    - No new post (or sync page) starts.
    - The post in flight finishes embedding and is saved to the index and catalog.
    - The job thread then reports that it has stopped, and only then does the process exit.
    - Work not yet started is left for the next start's reconcile, which already picks it up.
  - **Owner decision.** "Complete" means finishing the in-flight post, not the whole reconcile run. A full Gemma2 reconcile can take many minutes, and the spec expects a
    prompt exit followed by SIGTERM, then SIGKILL.
  - The wait is bounded. If the bound is exceeded, the exit says so on stderr, and nothing is left
    half-written (atomic writes).
  - Shutdown order: stop accepting work, let the job reach its boundary, close the server, drain
    the embedder.
- Update `docs/domain/app.md` R-1 and ADR 0007, which still mark the EOF assumption UNVERIFIED.
- **Research facts (researcher, 2026-12-02).** UNVERIFIED items are marked.
  - **MCP spec 2026-07-28, stdio.** "Servers SHOULD exit promptly when their standard input is
    closed or reads return end-of-file. This is the primary graceful-shutdown signal and the only
    portable one."
    - "The server MAY initiate shutdown by closing its output stream to the client and exiting."
    - "If the server process exits unexpectedly, the client SHOULD restart it."
    - The client's sequence is: close stdin, wait, SIGTERM, then SIGKILL. 2025-11-25 says the
      same, apart from the restart clause.
  - **Framing.** Since 2025-11-25 each line is exactly one JSON-RPC message, and batches are no
    longer allowed. A bad line is a client bug, but it must not leave the server deaf.
  - **Java SDK 2.0.1 `StdioServerTransportProvider`.** Every exit from the reader loop goes through
    `finally { isClosing=true; session.close(); inboundSink.tryEmitComplete(); }`: end of file, a
    bad line, an oversized line, or an `IOException`. The SDK exposes **no** close callback or
    `Mono` to observe this. `McpSyncServer` close notifications are UNVERIFIED.
  - **Other SDKs.** The TypeScript and Python SDKs end their transport on stdin end or close, and
    the process exits because nothing else keeps it alive. Our scheduler thread is what keeps the
    Java process alive.
  - **Parent death.** LSP has `processId` and says "If the parent process is not alive then the
    server should exit". MCP has no equivalent. Whether `ProcessHandle.parent().onExit()` fires
    reliably on macOS for a non-child process is UNVERIFIED, so a test on macOS is needed.
  - **JVM.** SIGTERM and SIGINT run shutdown hooks and SIGKILL does not. This is common knowledge,
    but no primary source names the signals.
- **Design direction (for the model).**
  - Treat "our stdin reader has stopped" as the end of the session, whatever the cause. That covers
    end of file, a read error, and the SDK's reader thread ending after a bad line. Then exit
    through the existing shutdown path. This is the spec's server-initiated shutdown.
  - Use a non-zero exit code when the reader stopped without end of file, so the client's restart
    clause applies.
  - **Parent-process watch (owner: include).** It's the only fix for the 20-day orphan, whose stdin
    never closed. Use `ProcessHandle.parent().onExit()`, with a test on macOS. If that proves
    unreliable for a non-child process, fall back to polling the parent's liveness.
  - The stop-between-units mechanism for in-flight indexing is built once, here. Phase 6's
    refresh timebox reuses it.

## Phase 2: contain errors (`feature/contain-errors`)

Review findings: concurrency 3, sync 3, lifecycle 3 and lifecycle 4.

- An `Error` such as `OutOfMemoryError` or `LinkageError` in a sync or reconcile step is logged, and
  later runs still happen. At present it escapes `catch (RuntimeException)` and silently cancels the
  `scheduleWithFixedDelay` task.
- An `Error` in a tool handler still produces a tool-error reply, so the client never waits for a
  response that won't come.
- Decide, with research if needed, whether a fatal `Error` such as `OutOfMemoryError` should
  instead end the process cleanly, so the client restarts it. Phase 1's exit path makes that safe.

## Phase 3: resilient sync HTTP (`feature/sync-http-resilience`)

Review findings: sync 1, sync 4 and sync 5.

- A per-attempt timeout covers the whole response, body included. At present `JsonHttp` uses
  `send(…, ofString)`, and its request timeout stops once headers arrive.
- Bounded retry with backoff for transient failures: timeouts, connection resets and 5xx.
  Exhausted retries become `SourceUnavailable`, so the run is `PARTIAL` and nothing is withdrawn.
- A cap on the response size and on the number of pages, so a misbehaving source can't hold the
  single sync thread.

## Phase 4: short Blogger page (`feature/blogger-short-page`)

Review finding: sync 2.

- With no `changedSince`, a page shorter than the page size, when the feed's
  `openSearch$totalResults` says more remain, must not count as a complete listing. Otherwise live
  posts are withdrawn.
- Preferred: avoid the edge case where possible, for example by continuing to page on the reported
  total rather than stopping at a short page. Fall back to `SourceUnavailable`, giving `PARTIAL`
  with no withdrawals.

## Phase 5: settle unreachable images (`feature/settle-unreachable-images`)

Review finding: search 1.

- Minimal change: treat an unknown host and `ImageTooLargeToResize` as settled (`Rejected`) instead
  of `Pending`. A post with such an image then stops re-embedding on every reconcile.

## Phase 6: fresh results without blocking searches (`feature/search-triggered-refresh`)

Owner request, 2026-12-02. Today a newly published post appears only at the next scheduled run or
after a reconnect, and a search can queue behind indexing at the shared model lock. In the
in-process Gemma2 provider, the non-fair lock lets indexing take the lock back each time it is
released, holding a waiting search for up to a whole post (2 s measured).

- **A search triggers a refresh.** `search_posts` and `find_posts_like_image` answer at once from
  the current index. They also *request* an incremental sync and index on the job thread.
  - Requests coalesce: at most one is pending, and none starts within a minimum interval of the
    last refresh.
  - The search never waits for the refresh. A follow-up search sees whatever it indexed.
- **Refresh indexing is timeboxed.** A refresh runs for at most a short budget, then stops at the
  next unit boundary. It uses the same stop-between-units mechanism as phase 1's clean shutdown:
  the post in flight finishes and is saved.
  - Unfinished work is left for the next refresh or the scheduled reconcile.
  - The budget is sized so the refresh has usually finished before a follow-up search arrives.
- **Searches go first at the model lock.** A waiting query is served before the next indexing
  model call. Either a fair `ModelGate` or query priority will do. A query then waits at most one
  model call (one passage or one image), not a whole post. This applies to scheduled runs as well
  as refreshes.
- **Lifecycle doc.** The refresh trigger, the coalescing rule, the timebox and the priority rule
  go in `docs/reference/lifecycle.md`, and phase 0 already describes them as target behaviour.
  Phase 6 adds a new trigger, so it updates the job section.
- **Decisions for the model: settled** (owner, 2026-12-03; ADR 0014, app.md 3.12, lifecycle.md section 10):
  - the timebox is 5 s and the minimum interval is 5 minutes from the start of the last run of any kind. Both are constants,
    and requests inside the window are dropped, not deferred;
  - refresh indexing includes images;
  - `get_post` does not trigger a refresh;
  - a refresh is incremental only, with no `RECONCILE` upgrade and no reconcile step;
  - priority comes from a fair `ModelGate`. `onnx` and `gemma2-server` keep one model call per post for now;
  - refreshes log quietly: a line only when a site changed or failed.

## Operations (owner, no code change)

- Install current jars for both servers. The installed `blog-mcp-all.jar` and
  `build/libs/blog-mcp-gemma2.jar` predate the provider modules and the `search/indexes/` profile
  layout. Re-register them with `claude mcp add`.
- Kill orphaned server processes before reconnecting.
- Let the Gemma2 reconcile rebuild its index. The ~250 `*.json.corrupt` files under
  `~/.local/share/blog-mcp/search/index/gemma2-914f7f89-v1/` can then be deleted.
- `docs/blog/diagrams/lifecycle.png` is not the lifecycle diagram: it's a sign-in page screenshot.
  Check it was never published.
