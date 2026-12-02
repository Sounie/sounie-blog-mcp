package nz.sounie.blogmcp.app;

import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.search.application.ReconcileStop;

/**
 * The app's stop for the job: set once by the shutdown sequence, never cleared. Seen by catalog as
 * a {@link SyncStop} and by search as a {@link ReconcileStop}; {@code SyncAndReconcile} reads it
 * directly between steps (app.md 3.10).
 */
public final class StopRequest implements SyncStop, ReconcileStop {

  /** Requests the stop. */
  public void request() {
    throw new UnsupportedOperationException("not implemented yet");
  }

  @Override
  public boolean stopRequested() {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
