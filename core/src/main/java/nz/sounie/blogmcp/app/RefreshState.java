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

  /** Whether a refresh request at {@code now} is accepted, moving this state to {@code Pending}. */
  boolean accepts(Instant now);

  /** The state after a refresh request at {@code now}: {@code Pending} if accepted, else this. */
  RefreshState onRequest(Instant now);

  /** The state after any run (startup, scheduled or refresh) starts at {@code now}. */
  RefreshState onRunStarted(Instant now);

  /** The state after the pending refresh starts at {@code now}. */
  default RefreshState onRefreshStarted(Instant now) {
    return new Idle(now);
  }

  /** No refresh is pending. */
  record Idle(Instant lastRunStart) implements RefreshState {

    /** Accepted once the minimum interval has passed since the last run started. */
    @Override
    public boolean accepts(Instant now) {
      return !now.isBefore(lastRunStart.plus(MINIMUM_INTERVAL));
    }

    @Override
    public RefreshState onRequest(Instant now) {
      return accepts(now) ? new Pending(lastRunStart) : this;
    }

    @Override
    public RefreshState onRunStarted(Instant now) {
      return new Idle(now);
    }
  }

  /** A refresh has been handed to the job timer and has not started yet. */
  record Pending(Instant lastRunStart) implements RefreshState {

    /** Never: a request while a refresh is pending coalesces into it. */
    @Override
    public boolean accepts(Instant now) {
      return false;
    }

    @Override
    public RefreshState onRequest(Instant now) {
      return this;
    }

    @Override
    public RefreshState onRunStarted(Instant now) {
      return new Pending(now);
    }
  }
}
