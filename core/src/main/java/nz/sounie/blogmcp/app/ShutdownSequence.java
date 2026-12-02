package nz.sounie.blogmcp.app;

import java.io.PrintStream;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * What runs once the session has ended, once per process (app.md 3.10): request the stop and wait
 * for the job, close the server, drain the embedder. Later callers wait for the first to finish.
 */
public final class ShutdownSequence {

  /** The longest the sequence waits for the job's running run. */
  public static final Duration JOB_WAIT = Duration.ofSeconds(10);

  /** The longest a later caller waits for the sequence already running. */
  public static final Duration MAX_TOTAL = Duration.ofSeconds(20);

  private final StopRequest stop;
  private final JobTimer timer;
  private final Runnable closeServer;
  private final ShutdownDrain drain;
  private final PrintStream errors;

  /** Runs the steps at most once, whoever calls it first; any other caller's run does nothing. */
  private final FutureTask<Void> once = new FutureTask<>(this::steps, null);

  /**
   * @param closeServer closes the MCP server, bounded inside the server ({@code server::close})
   */
  public ShutdownSequence(
      StopRequest stop,
      JobTimer timer,
      Runnable closeServer,
      ShutdownDrain drain,
      PrintStream errors) {
    this.stop = Objects.requireNonNull(stop, "stop");
    this.timer = Objects.requireNonNull(timer, "timer");
    this.closeServer = Objects.requireNonNull(closeServer, "closeServer");
    this.drain = Objects.requireNonNull(drain, "drain");
    this.errors = Objects.requireNonNull(errors, "errors");
  }

  /** Runs the sequence, or waits for the run already in progress. */
  public void run() {
    once.run();
    awaitCompletion();
  }

  private void steps() {
    stop.request();
    timer.awaitStopped(JOB_WAIT).report(JOB_WAIT, errors);
    closeServer.run();
    drain.run();
  }

  /** Returns at once for the caller that ran the steps; a later caller waits, bounded. */
  private void awaitCompletion() {
    try {
      once.get(MAX_TOTAL.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      errors.println(
          "blog-mcp: the shutdown sequence did not finish within "
              + MAX_TOTAL.toSeconds()
              + " s; exiting anyway");
    } catch (ExecutionException e) {
      errors.println("blog-mcp: the shutdown sequence failed: " + e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
