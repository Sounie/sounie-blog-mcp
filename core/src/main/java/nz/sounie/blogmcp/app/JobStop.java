package nz.sounie.blogmcp.app;

import java.io.PrintStream;
import java.time.Duration;

/** The result of waiting for the job to stop (app.md 3.10). */
public enum JobStop {
  /** The running run returned, or none was running. */
  STOPPED,
  /** The bound passed with the run still going. */
  STILL_RUNNING;

  /** Writes one stderr line naming the bound if the job is still running; otherwise nothing. */
  public void report(Duration bound, PrintStream errors) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
