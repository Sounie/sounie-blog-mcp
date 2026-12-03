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

  /** The reason a stop gives when it prevents a request's first attempt. */
  private static final String NOT_REQUESTED = "not requested";

  /** Doubling more often than this would only overflow; the cap applies long before. */
  private static final int MAX_DOUBLINGS = 30;

  RetryPolicy {
    requireThat(attempts >= 1, "A retry policy needs at least one attempt: " + attempts);
    requireThat(!firstPause.isNegative(), "The first pause must not be negative: " + firstPause);
    requireThat(
        maxPause.compareTo(firstPause) >= 0,
        "The pause cap must not be below the first pause: " + maxPause);
  }

  private static void requireThat(boolean valid, String problem) {
    if (!valid) {
      throw new IllegalArgumentException(problem);
    }
  }

  /** {@code min(firstPause × 2^(failedAttempts − 1), maxPause)}. */
  Duration pauseAfter(int failedAttempts) {
    Duration doubled = firstPause.multipliedBy(1L << Math.min(failedAttempts - 1, MAX_DOUBLINGS));
    return doubled.compareTo(maxPause) < 0 ? doubled : maxPause;
  }

  /** Makes the first attempt, then retries a transient outcome under this policy. */
  AttemptOutcome run(Supplier<AttemptOutcome> attempt, Pause pause, SyncStop stop) {
    AttemptOutcome outcome = unlessStopped(stop, attempt, NOT_REQUESTED);
    for (int failedAttempts = 1; failedAttempts < attempts; failedAttempts++) {
      outcome = outcome.orElseRetry(retry(outcome, failedAttempts, attempt, pause, stop));
    }
    return outcome;
  }

  /** A retry after {@code failure}: guarded before the pause, then again before the attempt. */
  private Supplier<AttemptOutcome> retry(
      AttemptOutcome failure,
      int failedAttempts,
      Supplier<AttemptOutcome> attempt,
      Pause pause,
      SyncStop stop) {
    String reason = failure.reason();
    Supplier<AttemptOutcome> pauseThenAttempt =
        () -> {
          pause.pause(pauseAfter(failedAttempts));
          return unlessStopped(stop, attempt, reason);
        };
    return () -> unlessStopped(stop, pauseThenAttempt, reason);
  }

  /** {@code Stopped(reason)} without calling {@code next} once a stop is requested. */
  static AttemptOutcome unlessStopped(SyncStop stop, Supplier<AttemptOutcome> next, String reason) {
    return stop.stopRequested() ? new AttemptOutcome.Stopped(reason) : next.get();
  }
}
