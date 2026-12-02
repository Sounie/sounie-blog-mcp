package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AC-APP-66: only a job still running after the bound writes a line. */
class JobStopTest {

  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private final PrintStream errors = new PrintStream(stderr, true, StandardCharsets.UTF_8);

  private String stderr() {
    return stderr.toString(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName("AC-APP-66: STILL_RUNNING writes one stderr line naming the bound")
  void still_running_writes_one_line_naming_the_bound() {
    JobStop.STILL_RUNNING.report(Duration.ofSeconds(10), errors);

    assertThat(stderr().lines().toList())
        .singleElement(InstanceOfAssertFactories.STRING)
        .contains("10");
  }

  @Test
  @DisplayName("AC-APP-66: STOPPED writes nothing")
  void stopped_writes_nothing() {
    JobStop.STOPPED.report(Duration.ofSeconds(10), errors);

    assertThat(stderr()).isEmpty();
  }
}
