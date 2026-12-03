package nz.sounie.blogmcp.catalog.adapter.out;

import java.time.Duration;
import java.util.function.Supplier;
import nz.sounie.blogmcp.catalog.application.SyncStop;

/**
 * How many attempts a request gets and how long to pause between them; no pause or attempt starts
 * once the sync stop is requested (catalog.md 3.7).
 */
record RetryPolicy(int attempts, Duration firstPause, Duration maxPause) {

  /** 3 attempts, pausing 1 s then 2 s, capped at 4 s. */
  static final RetryPolicy SYNC = new RetryPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(4));

  /** {@code min(firstPause × 2^(failedAttempts − 1), maxPause)}. */
  Duration pauseAfter(int failedAttempts) {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** Makes the first attempt, then retries a transient outcome under this policy. */
  AttemptOutcome run(Supplier<AttemptOutcome> attempt, Pause pause, SyncStop stop) {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** {@code Stopped(reason)} without calling {@code next} once a stop is requested. */
  static AttemptOutcome unlessStopped(SyncStop stop, Supplier<AttemptOutcome> next, String reason) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
