package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-61 (unit): the parent watch reports {@code PARENT_GONE} once the watched process exits.
 * The watched handle is a real process; the subprocess proof for a non-child parent is in {@link
 * SessionEndJarTest}.
 */
class ParentWatchTest {

  @Test
  @DisplayName("AC-APP-61: PARENT_GONE is reported once the watched process dies, not before")
  void reports_parent_gone_once_the_watched_process_dies()
      throws IOException, InterruptedException {
    SessionEnd session = new SessionEnd();
    Process parent = new ProcessBuilder("sleep", "60").start();
    try {
      ParentWatch.start(parent.toHandle(), session);

      assertThat(SessionEnds.within(Duration.ofMillis(200), session))
          .as("nothing while the parent lives")
          .isEmpty();

      parent.destroy();

      assertThat(SessionEnds.within(Duration.ofSeconds(15), session))
          .contains(ExitTrigger.PARENT_GONE);
    } finally {
      parent.destroyForcibly();
    }
  }
}
