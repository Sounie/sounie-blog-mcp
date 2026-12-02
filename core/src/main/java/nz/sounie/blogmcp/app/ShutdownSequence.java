package nz.sounie.blogmcp.app;

import java.io.PrintStream;
import java.time.Duration;

/**
 * What runs once the session has ended, once per process (app.md 3.10): request the stop and wait
 * for the job, close the server, drain the embedder. Later callers wait for the first to finish.
 */
public final class ShutdownSequence {

  /** The longest the sequence waits for the job's running run. */
  public static final Duration JOB_WAIT = Duration.ofSeconds(10);

  /** The longest a later caller waits for the sequence already running. */
  public static final Duration MAX_TOTAL = Duration.ofSeconds(20);

  /**
   * @param closeServer closes the MCP server, bounded inside the server ({@code server::close})
   */
  public ShutdownSequence(
      StopRequest stop,
      JobTimer timer,
      Runnable closeServer,
      ShutdownDrain drain,
      PrintStream errors) {}

  /** Runs the sequence, or waits for the run already in progress. */
  public void run() {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
