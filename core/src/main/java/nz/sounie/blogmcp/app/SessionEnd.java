package nz.sounie.blogmcp.app;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/**
 * The moment the MCP session can no longer serve (app.md 3.10). The first exit trigger reported
 * wins; later ones change nothing.
 */
public final class SessionEnd {

  private final CompletableFuture<ExitTrigger> ended = new CompletableFuture<>();

  /** Records the trigger if it is the first. */
  public void report(ExitTrigger trigger) {
    ended.complete(trigger);
  }

  /**
   * Runs the action once, with the winning trigger, on the thread that reports it, before that
   * report returns (or at once, if the session has already ended). So the shutdown hook announces a
   * signal before it runs the shutdown sequence, whether or not {@code main} wakes in time.
   */
  public void whenEnded(Consumer<ExitTrigger> action) {
    ended.thenAccept(action);
  }

  /** Waits for the first report; the winning trigger. */
  public ExitTrigger await() throws InterruptedException {
    try {
      return ended.get();
    } catch (ExecutionException e) {
      // The future is only ever completed normally, by report.
      throw new IllegalStateException("the session end failed", e.getCause());
    }
  }
}
