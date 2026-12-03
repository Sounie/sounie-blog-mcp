package nz.sounie.blogmcp.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import nz.sounie.blogmcp.catalog.application.SyncStop;

/**
 * The per-refresh stop (app.md 3.12, glossary "Refresh timebox"): true once {@link #BUDGET} has
 * passed since the refresh started, or once the app's stop is requested. The sync consults it only
 * at unit boundaries, so the post in flight always finishes.
 */
final class RefreshTimebox implements SyncStop {

  /** How long a refresh may run before it stops at its next unit boundary. */
  static final Duration BUDGET = Duration.ofSeconds(5);

  private final Clock clock;
  private final Instant end;
  private final StopRequest stop;

  private RefreshTimebox(Clock clock, Instant end, StopRequest stop) {
    this.clock = clock;
    this.end = end;
    this.stop = stop;
  }

  /**
   * A timebox that starts now, by the clock.
   *
   * @param stop the app's stop request, which also ends the timebox
   */
  static RefreshTimebox start(Clock clock, StopRequest stop) {
    return new RefreshTimebox(clock, clock.instant().plus(BUDGET), stop);
  }

  @Override
  public boolean stopRequested() {
    return stop.stopRequested() || !clock.instant().isBefore(end);
  }
}
