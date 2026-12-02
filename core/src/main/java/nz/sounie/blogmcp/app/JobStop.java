package nz.sounie.blogmcp.app;

import java.io.PrintStream;
import java.time.Duration;

/** The result of waiting for the job to stop (app.md 3.10). */
public enum JobStop {
  /** The running run returned, or none was running. */
  STOPPED {
    @Override
    public void report(Duration bound, PrintStream errors) {
      // Nothing to say: the job stopped between units.
    }
  },
  /** The bound passed with the run still going. */
  STILL_RUNNING {
    @Override
    public void report(Duration bound, PrintStream errors) {
      errors.println(
          "blog-mcp: the sync-and-reconcile job is still running after "
              + bound.toSeconds()
              + " s; exiting anyway");
    }
  };

  /** Writes one stderr line naming the bound if the job is still running; otherwise nothing. */
  public abstract void report(Duration bound, PrintStream errors);
}
