package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpHeaders;
import java.util.Map;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.application.PostPresence;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * AC-CAT-48, AC-CAT-50 and AC-CAT-58: each outcome decides whether to retry and what the port
 * answers, for a listing and for a withdrawal confirmation.
 */
class AttemptOutcomeTest {

  private static final AttemptOutcome.Succeeded SUCCEEDED =
      new AttemptOutcome.Succeeded("[]", HttpHeaders.of(Map.of(), (name, value) -> true));
  private static final AttemptOutcome RETRIED = new AttemptOutcome.Permanent("from the retry");

  static Stream<AttemptOutcome> finalOutcomes() {
    return Stream.of(
        SUCCEEDED,
        new AttemptOutcome.Permanent("HTTP 400"),
        new AttemptOutcome.Gone("HTTP 404"),
        new AttemptOutcome.Stopped("HTTP 503"));
  }

  @ParameterizedTest
  @MethodSource("finalOutcomes")
  @DisplayName("AC-CAT-48 / AC-CAT-58: a success, a permanent failure, gone and a stop are final")
  void a_final_outcome_returns_itself_without_retrying(AttemptOutcome outcome) {
    ScriptedAttempts retry = ScriptedAttempts.of(RETRIED);

    assertThat(outcome.orElseRetry(retry)).isSameAs(outcome);
    assertThat(retry.calls()).isZero();
  }

  @Test
  @DisplayName("AC-CAT-48: a transient failure is retried, and the retry's outcome is used")
  void a_transient_failure_retries() {
    ScriptedAttempts retry = ScriptedAttempts.of(RETRIED);

    AttemptOutcome outcome = new AttemptOutcome.Transient("HTTP 503").orElseRetry(retry);

    assertThat(outcome).isSameAs(RETRIED);
    assertThat(retry.calls()).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-CAT-48: a success gives the response")
  void a_success_gives_the_response() {
    assertThat(SUCCEEDED.body()).isSameAs(SUCCEEDED);
  }

  @Test
  @DisplayName("AC-CAT-45: exhausted transient failures name the last failure and the attempts")
  void a_transient_failure_is_unavailable_after_three_attempts() {
    assertThatThrownBy(() -> new AttemptOutcome.Transient("HTTP 503 from x").body())
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("HTTP 503 from x")
        .hasMessageContaining("after 3 attempts");
  }

  @Test
  @DisplayName("AC-CAT-46: a permanent failure names its reason, not the attempts")
  void a_permanent_failure_is_unavailable_with_its_reason() {
    assertThatThrownBy(() -> new AttemptOutcome.Permanent("HTTP 404 from x").body())
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("HTTP 404 from x")
        .message()
        .doesNotContain("after 3 attempts");
  }

  @Test
  @DisplayName("AC-CAT-58: gone on a listing is unavailable naming the status, like a permanent")
  void gone_is_unavailable_for_a_listing_with_its_reason() {
    assertThatThrownBy(() -> new AttemptOutcome.Gone("HTTP 403 from x").body())
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("HTTP 403 from x")
        .message()
        .doesNotContain("after 3 attempts");
  }

  static Stream<Arguments> presences() {
    return Stream.of(
        Arguments.of(SUCCEEDED, PostPresence.PRESENT),
        Arguments.of(new AttemptOutcome.Gone("HTTP 404"), PostPresence.GONE),
        Arguments.of(new AttemptOutcome.Permanent("HTTP 400"), PostPresence.UNCONFIRMED),
        Arguments.of(new AttemptOutcome.Transient("HTTP 503"), PostPresence.UNREACHABLE),
        Arguments.of(new AttemptOutcome.Stopped("HTTP 503"), PostPresence.UNREACHABLE));
  }

  @ParameterizedTest(name = "{0} -> {1}")
  @MethodSource("presences")
  @DisplayName("AC-CAT-58: each final outcome answers a withdrawal confirmation")
  void each_outcome_answers_a_withdrawal_confirmation(
      AttemptOutcome outcome, PostPresence expected) {
    assertThat(outcome.presence()).isEqualTo(expected);
  }

  @Test
  @DisplayName("AC-CAT-48: a stopped outcome says it was not retried because of the stop")
  void a_stopped_outcome_is_unavailable_and_says_why() {
    assertThatThrownBy(() -> new AttemptOutcome.Stopped("HTTP 503 from x").body())
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("HTTP 503 from x")
        .hasMessageContaining("not retried: stop requested");
  }
}
