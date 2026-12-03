package nz.sounie.blogmcp.catalog.adapter.out;

import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class RetryPolicyTest {

  private static final AttemptOutcome SUCCEEDED =
      new AttemptOutcome.Succeeded("[]", HttpHeaders.of(Map.of(), (name, value) -> true));
  private static final AttemptOutcome.Permanent NOT_FOUND =
      new AttemptOutcome.Permanent("HTTP 404");

  private static AttemptOutcome.Transient transientFailure(String reason) {
    return new AttemptOutcome.Transient(reason);
  }

  private final RecordingPause pause = new RecordingPause();

  @Nested
  @DisplayName("AC-CAT-48: pauses and attempts")
  class PausesAndAttempts {

    @Test
    @DisplayName("AC-CAT-48: transient, transient, then success gives the success after 1 s, 2 s")
    void retries_transient_failures_and_uses_a_later_success() {
      ScriptedAttempts attempts =
          ScriptedAttempts.of(transientFailure("HTTP 503"), transientFailure("reset"), SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, SyncStop.NEVER);

      assertThat(outcome).isSameAs(SUCCEEDED);
      assertThat(attempts.calls()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @Test
    @DisplayName("AC-CAT-48: three transient failures give the last one, with no pause after it")
    void gives_the_last_transient_failure_once_attempts_are_used_up() {
      AttemptOutcome last = transientFailure("third");
      ScriptedAttempts attempts =
          ScriptedAttempts.of(transientFailure("first"), transientFailure("second"), last);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, SyncStop.NEVER);

      assertThat(outcome).isSameAs(last);
      assertThat(attempts.calls()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @Test
    @DisplayName("AC-CAT-48: a permanent failure first is returned after one call and no pause")
    void does_not_retry_a_permanent_failure() {
      ScriptedAttempts attempts = ScriptedAttempts.of(NOT_FOUND);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, SyncStop.NEVER);

      assertThat(outcome).isSameAs(NOT_FOUND);
      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-48: a success first is returned after one call and no pause")
    void does_not_retry_a_success() {
      ScriptedAttempts attempts = ScriptedAttempts.of(SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, SyncStop.NEVER);

      assertThat(outcome).isSameAs(SUCCEEDED);
      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-48: a 5-attempt policy doubles its pause up to the 4 s cap")
    void doubles_the_pause_up_to_the_cap() {
      RetryPolicy policy = new RetryPolicy(5, ofSeconds(1), ofSeconds(4));
      ScriptedAttempts attempts =
          ScriptedAttempts.of(
              transientFailure("1"),
              transientFailure("2"),
              transientFailure("3"),
              transientFailure("4"),
              transientFailure("5"));

      policy.run(attempts, pause, SyncStop.NEVER);

      assertThat(attempts.calls()).isEqualTo(5);
      assertThat(pause.pauses())
          .containsExactly(ofSeconds(1), ofSeconds(2), ofSeconds(4), ofSeconds(4));
    }

    @Test
    @DisplayName("AC-CAT-48: a 1-attempt policy never pauses (and zero pauses are allowed)")
    void a_single_attempt_policy_never_pauses() {
      RetryPolicy policy = new RetryPolicy(1, Duration.ZERO, Duration.ZERO);
      AttemptOutcome only = transientFailure("HTTP 503");
      ScriptedAttempts attempts = ScriptedAttempts.of(only);

      AttemptOutcome outcome = policy.run(attempts, pause, SyncStop.NEVER);

      assertThat(outcome).isSameAs(only);
      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @ParameterizedTest(name = "after {0} failed attempts: {1} s")
    @CsvSource({"1, 1", "2, 2", "3, 4", "4, 4", "10, 4"})
    @DisplayName("AC-CAT-48: the pause after n failures is min(1 s x 2^(n-1), 4 s)")
    void pause_after_failures_doubles_up_to_the_cap(int failedAttempts, int seconds) {
      assertThat(RetryPolicy.SYNC.pauseAfter(failedAttempts)).isEqualTo(ofSeconds(seconds));
    }
  }

  @Nested
  @DisplayName("AC-CAT-48: a policy must make sense")
  class Validation {

    static Stream<Object[]> invalidPolicies() {
      return Stream.of(
          new Object[] {"no attempts", 0, ofSeconds(1), ofSeconds(4)},
          new Object[] {"a negative first pause", 3, ofSeconds(-1), ofSeconds(4)},
          new Object[] {"a cap below the first pause", 3, ofSeconds(2), ofSeconds(1)});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidPolicies")
    @DisplayName("AC-CAT-48: rejects a policy that cannot retry sensibly")
    void rejects_a_policy_that_cannot_retry_sensibly(
        String description, int attempts, Duration firstPause, Duration maxPause) {
      assertThatThrownBy(() -> new RetryPolicy(attempts, firstPause, maxPause))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  @DisplayName("AC-CAT-50: a stop prevents further pauses and attempts")
  class Stop {

    private final AtomicBoolean stop = new AtomicBoolean();

    @Test
    @DisplayName("AC-CAT-50: a stop during a transient first attempt: no pause, no retry, Stopped")
    void a_stop_during_a_failing_attempt_prevents_the_pause_and_the_retry() {
      ScriptedAttempts attempts =
          ScriptedAttempts.during(
              () -> stop.set(true), transientFailure("HTTP 503"), SUCCEEDED, SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, stop::get);

      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
      assertThat(outcome).isInstanceOf(AttemptOutcome.Stopped.class);
      assertThatThrownBy(outcome::body)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("HTTP 503")
          .hasMessageContaining("not retried: stop requested");
    }

    @Test
    @DisplayName("AC-CAT-50: a stop during the first pause prevents the second attempt")
    void a_stop_during_a_pause_prevents_the_next_attempt() {
      RecordingPause stoppingPause = new RecordingPause(() -> stop.set(true));
      ScriptedAttempts attempts =
          ScriptedAttempts.of(transientFailure("HTTP 503"), SUCCEEDED, SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, stoppingPause, stop::get);

      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(stoppingPause.pauses()).containsExactly(ofSeconds(1));
      assertThat(outcome).isInstanceOf(AttemptOutcome.Stopped.class);
    }

    @Test
    @DisplayName("AC-CAT-50: a stop already requested makes no attempt and no pause")
    void a_stop_before_the_first_attempt_makes_no_attempt() {
      stop.set(true);
      ScriptedAttempts attempts = ScriptedAttempts.of(SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, stop::get);

      assertThat(attempts.calls()).isZero();
      assertThat(pause.pauses()).isEmpty();
      assertThat(outcome).isInstanceOf(AttemptOutcome.Stopped.class);
      assertThatThrownBy(outcome::body)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("not retried: stop requested");
    }

    static Stream<AttemptOutcome> finalOutcomes() {
      return Stream.of(SUCCEEDED, NOT_FOUND);
    }

    @ParameterizedTest
    @MethodSource("finalOutcomes")
    @DisplayName("AC-CAT-50: a stop during an attempt that succeeds or fails permanently keeps it")
    void a_stop_does_not_change_a_final_outcome(AttemptOutcome finalOutcome) {
      ScriptedAttempts attempts = ScriptedAttempts.during(() -> stop.set(true), finalOutcome);

      AttemptOutcome outcome = RetryPolicy.SYNC.run(attempts, pause, stop::get);

      assertThat(outcome).isSameAs(finalOutcome);
      assertThat(attempts.calls()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-50: the guard gives Stopped with the reason and does not call next")
    void the_guard_does_not_call_next_once_a_stop_is_requested() {
      ScriptedAttempts next = ScriptedAttempts.of(SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.unlessStopped(() -> true, next, "HTTP 503");

      assertThat(outcome).isEqualTo(new AttemptOutcome.Stopped("HTTP 503"));
      assertThat(next.calls()).isZero();
    }

    @Test
    @DisplayName("AC-CAT-50: the guard gives next's outcome when no stop is requested")
    void the_guard_calls_next_when_no_stop_is_requested() {
      ScriptedAttempts next = ScriptedAttempts.of(SUCCEEDED);

      AttemptOutcome outcome = RetryPolicy.unlessStopped(SyncStop.NEVER, next, "HTTP 503");

      assertThat(outcome).isSameAs(SUCCEEDED);
      assertThat(next.calls()).isEqualTo(1);
    }
  }
}
