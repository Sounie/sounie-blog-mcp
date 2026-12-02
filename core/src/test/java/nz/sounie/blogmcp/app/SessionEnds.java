package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded waits on a {@link SessionEnd}, so a test never hangs the build. */
final class SessionEnds {

  private SessionEnds() {}

  /** {@link SessionEnd#await()} on a daemon thread, so the caller can bound the wait. */
  static CompletableFuture<ExitTrigger> awaiting(SessionEnd session) {
    CompletableFuture<ExitTrigger> result = new CompletableFuture<>();
    Thread.ofPlatform()
        .daemon()
        .start(
            () -> {
              try {
                result.complete(session.await());
              } catch (InterruptedException | RuntimeException e) {
                result.completeExceptionally(e);
              }
            });
    return result;
  }

  /** The winning trigger, or empty if none was reported within the timeout. */
  static Optional<ExitTrigger> within(Duration timeout, SessionEnd session)
      throws InterruptedException {
    try {
      return Optional.of(awaiting(session).get(timeout.toNanos(), TimeUnit.NANOSECONDS));
    } catch (TimeoutException e) {
      return Optional.empty();
    } catch (ExecutionException e) {
      throw new CompletionException(e.getCause());
    }
  }
}
