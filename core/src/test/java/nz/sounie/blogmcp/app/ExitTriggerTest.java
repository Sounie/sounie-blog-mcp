package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * AC-APP-55, AC-APP-70: each exit trigger owns its exit status and its description (ADR 0012, ADR
 * 0013).
 */
class ExitTriggerTest {

  private final RecordingProcessExit exit = new RecordingProcessExit();

  @ParameterizedTest
  @CsvSource({"INPUT_CLOSED, 0", "PARENT_GONE, 0", "INPUT_FAILED, 74", "READER_STOPPED, 76"})
  @DisplayName("AC-APP-55: each trigger leaves with its own status")
  void each_trigger_leaves_with_its_own_status(ExitTrigger trigger, int status) {
    trigger.leave(exit);

    assertThat(exit.statuses()).containsExactly(status);
  }

  @Test
  @DisplayName("AC-APP-55: a signal leaves the status to the JVM and calls no exit")
  void a_signal_leaves_without_calling_exit() {
    ExitTrigger.SIGNALLED.leave(exit);

    assertThat(exit.statuses()).isEmpty();
  }

  @Test
  @DisplayName("AC-APP-55, AC-APP-70: each trigger has a distinct, non-blank description")
  void each_trigger_has_a_distinct_non_blank_description() {
    assertThat(Arrays.stream(ExitTrigger.values()).map(ExitTrigger::description))
        .allSatisfy(description -> assertThat(description).isNotBlank())
        .doesNotHaveDuplicates();
  }

  @Test
  @DisplayName("AC-APP-70: a fatal error leaves with status 70")
  void a_fatal_error_leaves_with_status_70() {
    ExitTrigger.FATAL_ERROR.leave(exit);

    assertThat(exit.statuses()).containsExactly(70);
  }

  @Test
  @DisplayName(
      "AC-APP-70: the fatal-error description says the server is stopping after a fatal error so"
          + " the client can restart it")
  void fatal_error_description_says_stopping_after_a_fatal_error_so_the_client_can_restart() {
    assertThat(ExitTrigger.FATAL_ERROR.description())
        .containsIgnoringCase("fatal")
        .containsIgnoringCase("restart");
  }

  @Test
  @DisplayName("AC-APP-55: the reader-stopped description names an unreadable or oversized line")
  void reader_stopped_description_names_an_unreadable_or_oversized_line() {
    assertThat(ExitTrigger.READER_STOPPED.description())
        .containsIgnoringCase("line")
        .containsAnyOf("unreadable", "oversized");
  }
}
