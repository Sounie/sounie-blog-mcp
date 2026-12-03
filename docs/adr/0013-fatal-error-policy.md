# 13. Contain errors; exit only on a fatal JVM error

Date: 2026-12-03

## Status
Accepted (2026-12-03, by the owner; server robustness plan, phase 2; branch `feature/contain-errors`). It extends ADR 0012
decision 2 ("Exit statuses") with one trigger.

Owner rulings, 2026-12-03:
- `StackOverflowError` is fatal, like every other `VirtualMachineError` (app.md Q-EC1);
- `FATAL_ERROR` exits with 70 (`EX_SOFTWARE`) (app.md Q-EC2).

## Context
- The review of 2026-12-02 found two places where an `Error` escapes our containment, which catches only `RuntimeException`:
  - `SyncAndReconcile`'s step isolation. The `Error` reaches `ScheduledExecutorService.scheduleWithFixedDelay`, whose documented
    contract suppresses every later execution once a run throws. No more syncs happen that session, and nothing is logged.
  - `ToolFailures.guard`. The `Error` reaches the SDK, and the client may wait for a reply that never comes.
- Phase 1 (ADR 0012) gave every way the session ends one path: report an `ExitTrigger` to `SessionEnd`, run the bounded
  `ShutdownSequence` (stop between units, close the server gracefully, drain the embedder), and exit with the trigger's status.
  Non-zero means "the client may still be there and should restart me". The MCP stdio spec says the client SHOULD restart a server
  that exits unexpectedly.
- Owner rulings: lean scope; well-established patterns; one agent at a time; rely on documented API behaviour and our own tests,
  without researching JDK or library internals.
- The JDK's Javadoc documents `VirtualMachineError` (`OutOfMemoryError`, `StackOverflowError`, `InternalError`, `UnknownError`)
  as thrown when "the Java Virtual Machine is broken or has run out of resources necessary for it to continue operating".
  `LinkageError` is documented as a class's dependency having changed incompatibly; its subclasses include
  `NoClassDefFoundError`, `UnsatisfiedLinkError` (e.g. a provider's missing native library) and `ExceptionInInitializerError`.

## Decision
1. **Contain every `Error` where we already contain `RuntimeException`**: `SyncAndReconcile`'s step isolation and
   `ToolFailures.guard` catch `RuntimeException | Error`. The job logs one line and goes on to the next step and later runs; the
   tool returns the generic tool error. No other catch site changes.
2. **Exit only on a fatal error, which is a `VirtualMachineError`.** `ErrorSeverity` (`app`) is the one owner of the decision,
   by the thrown type only (causes are not inspected). `FATAL` reports a new trigger, `ExitTrigger.FATAL_ERROR`, to the session
   end; `CONTAINED` does nothing more. Every other `Error` is contained like a `RuntimeException`.
3. **`FATAL_ERROR` exits with status 70** (`EX_SOFTWARE`, from `sysexits.h`, like 74 and 76), through the unchanged shutdown
   sequence.
4. **One escalation callback.** Both containing sites hand whatever they catch to `ErrorSeverity.escalationTo(session)` (a
   `Consumer<Throwable>`, so `app.mcp` still never depends on `app`), **before** logging it, so a second `OutOfMemoryError`
   while logging can't prevent the exit.
5. **The tool reply is best effort.** The handler still returns its tool error to the SDK, but the session has already ended,
   so `main` closes the server at the same time, and nothing orders the two. The reply is written if it gets out before the
   stream closes. Otherwise the client sees the server exit with status 70, which MCP clients already handle as a server crash.
   Either way nothing hangs (app.md AC-APP-73). Ordering the reply first would need a wait for calls in flight, or a hook on
   the sent response with a fallback. We judged that too much machinery for a rare failure that ends the process anyway.

## Alternatives considered
- **Log and keep going for every `Error`.** Rejected: after an `OutOfMemoryError` or an `InternalError` the JVM may be unable to
  serve correctly while staying alive, which is the "alive but deaf" state phase 1 set out to end. A restart is cheap: the
  index is persisted, and the startup reconcile resumes indexing.
- **Exit on every `Error`.** Rejected: a `LinkageError` recurs deterministically in one code path (the next start hits it again),
  so exiting would only add a restart loop and take down the tools that still work. Logging it and letting the next run or call
  try again (or report it, as `ModelGate` already does for a native library that fails to load) keeps the server useful.
- **`-XX:+ExitOnOutOfMemoryError`.** Rejected: it goes on the client's command line (`claude mcp add`), which we don't control,
  covers only `OutOfMemoryError`, and bypasses the clean stop.
- **A default uncaught-exception handler for all threads.** Not adopted: the review proved only the job and tool paths, and the
  SDK's reader thread already ends the session if it dies.

## Consequences
- An `Error` can no longer silently stop the sync schedule or leave a tool call unanswered.
- A fatal error costs a restart, with the post in flight saved if the JVM still can. If a fatal error is deterministic (for
  example, a post whose parsing always overflows the stack), each restart reaches it again; the server still serves tools until
  then. The owner accepted this for `StackOverflowError` (app.md Q-EC1).
- An `Error` skips the rest of its step (per-site and per-post isolation still catch only `RuntimeException`); the next run
  redoes it.
- One more exit status, 70, in the client-facing contract (lifecycle.md section 2).
