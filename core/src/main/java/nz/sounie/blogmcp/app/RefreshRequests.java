package nz.sounie.blogmcp.app;

import java.time.Clock;
import nz.sounie.blogmcp.catalog.domain.site.SyncInterval;

/**
 * Holds the refresh state and hands exactly one refresh task to the job timer per accepted request
 * (app.md 3.12). It also wraps the job, so that every startup and scheduled run records its start.
 * The initial state is {@code Idle(construction instant)}, because the startup run begins at once.
 */
public final class RefreshRequests {

  /**
   * @param job the sync-and-reconcile job, whose {@code refresh} each accepted request runs
   * @param timer the job timer; accepted requests go to {@link JobTimer#runOnce}
   * @param clock the instant source ({@code adapters.clock()} in production)
   * @param stop the app's stop request, which also ends every refresh timebox
   */
  RefreshRequests(SyncAndReconcile job, JobTimer timer, Clock clock, StopRequest stop) {
    throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-75");
  }

  /**
   * Asks for a refresh. Never blocks, never throws: either hands one refresh task to the timer or
   * is ignored.
   */
  public void request() {
    throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-75");
  }

  /**
   * Asks the timer to run the job now and then with the interval as a fixed delay; each run records
   * its start first.
   */
  public void schedule(SyncInterval interval) {
    throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-75");
  }
}
