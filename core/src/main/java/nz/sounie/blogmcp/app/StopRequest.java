package nz.sounie.blogmcp.app;

import nz.sounie.blogmcp.shared.job.StopSignal;

/** The app's stop signal for the job: set once by the shutdown sequence, never cleared. */
public final class StopRequest implements StopSignal {

  /** Requests the stop. */
  public void request() {
    throw new UnsupportedOperationException("not implemented yet");
  }

  @Override
  public boolean stopRequested() {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
