package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-76: the refresh timebox stops a refresh 5 seconds after it starts, or at once on shutdown.
 * Time is passed with a settable clock, never by sleeping.
 */
class RefreshTimeboxTest {

  private static final Instant START = Instant.parse("2026-12-03T10:00:00Z");

  private final SettableClock clock = new SettableClock(START);
  private final StopRequest stop = new StopRequest();

  @Test
  @DisplayName("AC-APP-76: the timebox runs out 5 seconds after the refresh starts, not before")
  void runs_out_five_seconds_after_the_start() {
    RefreshTimebox timebox = RefreshTimebox.start(clock, stop);

    assertThat(timebox.stopRequested()).as("at the start").isFalse();
    clock.set(START.plusMillis(4_999));
    assertThat(timebox.stopRequested()).as("at 10:00:04.999").isFalse();
    clock.set(START.plusSeconds(5));
    assertThat(timebox.stopRequested()).as("at 10:00:05").isTrue();
    clock.set(START.plusSeconds(60));
    assertThat(timebox.stopRequested()).as("at 10:01:00").isTrue();
    assertThat(RefreshTimebox.BUDGET).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  @DisplayName("AC-APP-76: the app's stop request ends the timebox at once")
  void the_app_stop_request_ends_the_timebox() {
    RefreshTimebox timebox = RefreshTimebox.start(clock, stop);

    stop.request();
    clock.set(START.plusSeconds(1));

    assertThat(timebox.stopRequested()).isTrue();
  }

  @Test
  @DisplayName("AC-APP-76: the budget counts from the moment the timebox starts")
  void the_budget_counts_from_the_start() {
    clock.set(START.plusSeconds(3));
    RefreshTimebox timebox = RefreshTimebox.start(clock, stop);

    clock.set(START.plusSeconds(7));

    assertThat(timebox.stopRequested()).as("4 s after it started").isFalse();
  }
}
