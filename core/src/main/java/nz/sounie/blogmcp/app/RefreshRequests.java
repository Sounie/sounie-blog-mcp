package nz.sounie.blogmcp.app;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import nz.sounie.blogmcp.catalog.domain.site.SyncInterval;

/**
 * Holds the refresh state and hands exactly one refresh task to the job timer per accepted request
 * (app.md 3.12). It also wraps the job, so that every startup and scheduled run records its start.
 * The initial state is {@code Idle(construction instant)}, because the startup run begins at once.
 */
public final class RefreshRequests {

  private final SyncAndReconcile job;
  private final JobTimer timer;
  private final Clock clock;
  private final StopRequest stop;
  private final AtomicReference<RefreshState> state;

  /**
   * @param job the sync-and-reconcile job, whose {@code refresh} each accepted request runs
   * @param timer the job timer; accepted requests go to {@link JobTimer#runOnce}
   * @param clock the instant source ({@code adapters.clock()} in production)
   * @param stop the app's stop request, which also ends every refresh timebox
   */
  RefreshRequests(SyncAndReconcile job, JobTimer timer, Clock clock, StopRequest stop) {
    this.job = Objects.requireNonNull(job, "job");
    this.timer = Objects.requireNonNull(timer, "timer");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.stop = Objects.requireNonNull(stop, "stop");
    this.state = new AtomicReference<>(new RefreshState.Idle(clock.instant()));
  }

  /**
   * Asks for a refresh. Never blocks, never throws: either hands one refresh task to the timer or
   * is ignored. Of concurrent requests, only the one whose update moved the state to {@code
   * Pending} hands the task over, because the transitions are pure.
   */
  public void request() {
    Instant now = clock.instant();
    RefreshState before = state.getAndUpdate(current -> current.onRequest(now));
    if (before.accepts(now)) {
      timer.runOnce(this::refresh);
    }
  }

  /**
   * Asks the timer to run the job now and then with the interval as a fixed delay; each run records
   * its start first.
   */
  public void schedule(SyncInterval interval) {
    timer.runNowThenEvery(interval.value(), this::run);
  }

  /** A startup or scheduled run: records its start, then runs the job's steps. */
  private void run() {
    Instant now = clock.instant();
    state.updateAndGet(current -> current.onRunStarted(now));
    job.run();
  }

  /** The handed-over refresh: records its start, then runs under a fresh timebox. */
  private void refresh() {
    Instant now = clock.instant();
    state.updateAndGet(current -> current.onRefreshStarted(now));
    job.refresh(RefreshTimebox.start(clock, stop));
  }
}
