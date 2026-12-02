# 12. Session end and clean stop between units of work

Date: 2026-12-03

## Status
Accepted (2026-12-03, by the owner; server robustness plan, phase 1; branch `feature/server-lifecycle`). It amends ADR 0007
decision 5 ("Exit").

Owner rulings, 2026-12-03:
- keep 74 and 76 as distinct exit codes;
- `PARENT_GONE` exits with 0;
- the stop contract is a one-method port per context (`catalog.application.SyncStop`, `search.application.ReconcileStop`), not a
  `shared` package: `LayeringTest.search_core_does_not_see_the_published_language` stays as it is (revised ruling, 2026-12-03);
- whether the SDK's session close reaches the session transport (Q-LC1) is not researched. AC-APP-58 proves it against the real
  SDK. If it fails, the implementer picks another mechanism and records it here.

## Context
- On 2026-12-02 one `blog-mcp` process stayed alive but stopped answering, and another outlived its client by about 20 days.
  In both, `main` was parked in `EndOfInputWatch.awaitEnd`, which counts down only when `read()` returns -1.
- Researcher, 2026-12-02: in MCP Java SDK 2.0.1, every exit from `StdioServerTransportProvider`'s reader loop (end of file, a bad
  line, an oversized line, an `IOException`) closes the session, but the SDK exposes no callback for it.
- MCP spec 2026-07-28, stdio: the server SHOULD exit promptly when stdin closes; it MAY initiate shutdown by closing its output
  and exiting; the client SHOULD restart a server that exits unexpectedly. The client's sequence is to close stdin, wait, send
  SIGTERM, then SIGKILL. LSP's `processId` rule ends the server when its parent dies; MCP has no equivalent.
- Every exit interrupted the job thread (`shutdownNow`), so a post embedded but not yet saved was lost and redone next time.
- Owner decisions (plan, phase 1): exit whenever the session can no longer serve; use a non-zero status when the reader stopped
  without end of file; include a parent watch; a clean stop finishes the **post in flight**, not the whole run; build the
  stop-between-units mechanism once, for phase 6 to reuse.

## Decision
1. **One session end, many detectors.** `SessionEnd` (`app`) records the first `ExitTrigger` reported and ignores the rest.
   The detectors are:
   - `EndOfInputWatch`: `INPUT_CLOSED` at end of file, and `INPUT_FAILED` on an `IOException`, which it rethrows unchanged;
   - `BlogMcpServer`: `READER_STOPPED` when the SDK's session transport is closed for any reason. It builds the server on a
     decorator of the SDK's `McpServerTransportProvider` that wraps the session transport. AC-APP-58 proves that
     `McpServerSession.close()` reaches the transport's `close()` (app.md Q-LC1). The ACs are black-box, so any mechanism that
     passes them will do;
   - `ParentWatch`: `PARENT_GONE`, through `onExit()` on the handle from `ProcessHandle.current().parent()`, taken once at
     startup. Only documented JDK API is used. A subprocess test that kills a real parent on macOS and Linux proves it
     (AC-APP-61), so there is no fallback unless that test fails. With no parent at startup, one stderr line and no watch;
   - `ShutdownHook`: `SIGNALLED` on SIGTERM or SIGINT.
2. **Exit statuses.** Non-zero means "the client may still be there and should restart me":

   | Trigger | Status |
   |---|---|
   | `INPUT_CLOSED` | 0 |
   | `PARENT_GONE` | 0 (nobody is left to restart it) |
   | `INPUT_FAILED` | 74 (`EX_IOERR`) |
   | `READER_STOPPED` | 76 (`EX_PROTOCOL`) |
   | `SIGNALLED` | the JVM's signal status (143 or 130); ours is not used |
   | startup failure | 1 (unchanged) |

   Each `ExitTrigger` owns its status and description (`leave(ProcessExit)`), so no caller branches on it. Status 0 after SIGTERM
   is **not** pursued. It would need `Runtime.halt` in the hook, which skips the remaining hooks (including `deleteOnExit`
   cleanup of the in-process Gemma2 model directory), or the unsupported `sun.misc.Signal`. The client sent the signal itself,
   so it doesn't apply the restart clause to that exit.
3. **One shutdown sequence, run once.** `ShutdownSequence` (`app`):
   1. request the stop, then wait for the job for at most 10 s (never interrupting it);
   2. close the server, waiting at most 2 s;
   3. drain the embedder (`ShutdownDrain`, 5 s, unchanged).

   The first caller runs it. A later caller, such as the hook during a signal or `main` after the hook began, waits for it to
   finish, at most 20 s. The hook never waits for `main`, whose `System.exit` blocks once the JVM is shutting down. Exceeding a
   bound writes one stderr line, and the exit continues.
4. **Stop between units, through one port per context** ("whoever uses it owns it", ADR 0006):
   - **The ports:** `catalog.application.SyncStop` and `search.application.ReconcileStop`. Each has one method,
     `stopRequested()`, and a `NEVER` constant.
   - **Who consults them:**
     - `SyncAllSites` uses `SyncStop` over the posts of a removed site, and passes it to `SyncSite`.
     - `SyncSite` passes it to `SyncRun`, which checks it before each page and over each page's entries.
     - `ReconcileIndex` uses `ReconcileStop` between decisions.
     - `SyncAndReconcile` (`app`) checks the app's `StopRequest` between steps.

     The use cases take the port as a per-run parameter, so phase 6 can pass a refresh's timebox.
   - **Where the boundary lives:** there is no shared helper. Each loop over units ends with
     `takeWhile(unit -> !stop.stopRequested())` at the loop itself. That boundary behaviour is part of each loop's own
     acceptance criterion (AC-APP-63, 64, 65), so a helper would add a type without removing a test.
   - **Outcomes:** a stopped sync reports `SyncOutcome.STOPPED`, with the `PARTIAL` checkpoint and withdrawal rules.
   - **Who requests it:** the app's `StopRequest` implements both ports (and is read directly by `SyncAndReconcile`), and is
     tested once (AC-APP-62). `ExecutorJobTimer.awaitStopped` uses `shutdown()` plus `awaitTermination`, never `shutdownNow()`.
   - **Why not a shared package:** `search`'s domain and application layers may not see `shared`
     (`LayeringTest.search_core_does_not_see_the_published_language`). Two one-method interfaces are cheaper than weakening that
     rule.
5. **In-flight work.** A page fetch in flight is awaited within the job bound, never interrupted; it writes nothing, so after
   the bound the process exits around it. Tool calls during Stopping are answered until the server closes; no refusal logic.

## Consequences
- The deaf process and the orphan cannot happen: every way the session can end now ends the process.
- A clean exit loses no embedded post unless SIGKILL arrives first. Claude Code's wait before SIGTERM is unverified and may be
  shorter than a Gemma2 post. Atomic writes keep the data consistent either way, and the next startup reconcile finishes the work.
- An exit can take up to about 17 s when the job is mid-post and the model is slow. That happens only when no client is pushing
  with signals.
- Two one-method stop ports, one per context, with no change to the ArchUnit rules. Phase 6 implements both again for its
  refresh timebox.
- `app.mcp` depends on one more SDK interface (`McpServerTransportProvider` and the session transport) through a decorator, so an
  SDK upgrade must re-run AC-APP-58.
- New subprocess tests (AC-APP-59 to 61) run under `jarTest`; AC-APP-61 must pass on macOS as well as Linux CI.
