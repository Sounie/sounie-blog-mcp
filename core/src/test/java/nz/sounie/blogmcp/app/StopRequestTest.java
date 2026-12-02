package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The app's stop request (app.md 3.10): set once, never cleared. */
class StopRequestTest {

  @Test
  @DisplayName("AC-APP-67: a stop request is seen once made and is never cleared")
  void a_stop_request_is_seen_once_made_and_never_cleared() {
    StopRequest stop = new StopRequest();

    assertThat(stop.stopRequested()).as("before the request").isFalse();

    stop.request();
    stop.request();

    assertThat(stop.stopRequested()).isTrue();
  }
}
