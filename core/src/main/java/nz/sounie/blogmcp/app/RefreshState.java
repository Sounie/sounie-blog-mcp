package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.time.Instant;

/**
 * What the refresh coalescing knows (app.md 3.12, glossary "Refresh state"): {@link Idle} or {@link
 * Pending}, each holding the start of the last run of any kind. Each variant owns its transitions.
 * Immutable and pure: it is given the instant, never reads a clock.
 */
sealed interface RefreshState {

  /** A request less than this after the last run started is ignored. */
  Duration MINIMUM_INTERVAL = Duration.ofMinutes(5);

  /** The state after a refresh request at {@code now}: {@code Pending} if accepted, else this. */
  RefreshState onRequest(Instant now);

  /** The state after any run (startup, scheduled or refresh) starts at {@code now}. */
  RefreshState onRunStarted(Instant now);

  /** The state after the pending refresh starts at {@code now}. */
  RefreshState onRefreshStarted(Instant now);

  /** No refresh is pending. */
  record Idle(Instant lastRunStart) implements RefreshState {

    @Override
    public RefreshState onRequest(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }

    @Override
    public RefreshState onRunStarted(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }

    @Override
    public RefreshState onRefreshStarted(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }
  }

  /** A refresh has been handed to the job timer and has not started yet. */
  record Pending(Instant lastRunStart) implements RefreshState {

    @Override
    public RefreshState onRequest(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }

    @Override
    public RefreshState onRunStarted(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }

    @Override
    public RefreshState onRefreshStarted(Instant now) {
      throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-74");
    }
  }
}
