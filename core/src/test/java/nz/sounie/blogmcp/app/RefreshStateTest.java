package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import nz.sounie.blogmcp.app.RefreshState.Idle;
import nz.sounie.blogmcp.app.RefreshState.Pending;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-74: a refresh request is accepted only when none is pending and the last run started at
 * least 5 minutes ago. Every coalescing rule is tested here, on the pure type, and nowhere else.
 */
class RefreshStateTest {

  private static Instant at(String time) {
    return Instant.parse("2026-12-03T" + time + "Z");
  }

  @Test
  @DisplayName("AC-APP-74: a request less than 5 minutes after the last run started is ignored")
  void ignores_a_request_inside_the_minimum_interval() {
    RefreshState idle = new Idle(at("10:00:00"));

    assertThat(idle.onRequest(at("10:04:59.999"))).isEqualTo(idle);
  }

  @Test
  @DisplayName("AC-APP-74: a request exactly 5 minutes after the last run started is accepted")
  void accepts_a_request_exactly_at_the_minimum_interval() {
    RefreshState idle = new Idle(at("10:00:00"));

    assertThat(idle.onRequest(at("10:05:00"))).isEqualTo(new Pending(at("10:00:00")));
    assertThat(RefreshState.MINIMUM_INTERVAL).isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  @DisplayName("AC-APP-74: a request while a refresh is pending coalesces into it")
  void a_request_while_pending_coalesces() {
    RefreshState pending = new Pending(at("10:00:00"));

    assertThat(pending.onRequest(at("11:00:00"))).isEqualTo(pending);
  }

  @Test
  @DisplayName("AC-APP-74: the start of any run is recorded, keeping the variant")
  void a_run_start_is_recorded_in_either_variant() {
    assertThat(new Idle(at("10:00:00")).onRunStarted(at("10:07:00")))
        .isEqualTo(new Idle(at("10:07:00")));
    assertThat(new Pending(at("10:00:00")).onRunStarted(at("10:07:00")))
        .isEqualTo(new Pending(at("10:07:00")));
  }

  @Test
  @DisplayName("AC-APP-74: the pending refresh starting makes the state idle from that instant")
  void the_refresh_starting_returns_to_idle() {
    assertThat(new Pending(at("10:07:00")).onRefreshStarted(at("10:08:00")))
        .isEqualTo(new Idle(at("10:08:00")));
    // app.md 3.12 decision table: onRefreshStarted(now) gives Idle(now) from either variant.
    assertThat(new Idle(at("10:07:00")).onRefreshStarted(at("10:08:00")))
        .isEqualTo(new Idle(at("10:08:00")));
  }

  @Test
  @DisplayName("AC-APP-74: a request before the last run started (the clock went back) is ignored")
  void ignores_a_request_when_the_clock_went_back() {
    RefreshState idle = new Idle(at("10:00:00"));

    assertThat(idle.onRequest(at("09:59:00"))).isEqualTo(idle);
  }
}
