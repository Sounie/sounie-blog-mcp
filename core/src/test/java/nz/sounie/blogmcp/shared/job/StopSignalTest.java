package nz.sounie.blogmcp.shared.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AC-APP-62: work stops at the next unit boundary, never inside a unit. */
class StopSignalTest {

  private final AtomicBoolean stop = new AtomicBoolean();
  private final StopSignal signal = stop::get;
  private final List<String> handled = new ArrayList<>();

  private void handle(int unit) {
    handled.add("start " + unit);
    if (unit == 2) {
      stop.set(true);
    }
    handled.add("end " + unit);
  }

  @Test
  @DisplayName("AC-APP-62: a stop requested inside unit 2 lets it finish and starts no unit 3")
  void a_stop_requested_inside_a_unit_lets_it_finish_and_starts_no_other() {
    signal.untilStopped(Stream.of(1, 2, 3)).forEach(this::handle);

    assertThat(handled).containsExactly("start 1", "end 1", "start 2", "end 2");
  }

  @Test
  @DisplayName("AC-APP-62: a stop requested before the first unit starts no unit")
  void a_stop_requested_before_the_first_unit_starts_none() {
    stop.set(true);

    signal.untilStopped(Stream.of(1, 2, 3)).forEach(this::handle);

    assertThat(handled).isEmpty();
  }

  @Test
  @DisplayName("AC-APP-62: StopSignal.NEVER lets every unit through")
  void never_lets_every_unit_through() {
    assertThat(StopSignal.NEVER.untilStopped(Stream.of(1, 2, 3))).containsExactly(1, 2, 3);
    assertThat(StopSignal.NEVER.stopRequested()).isFalse();
  }
}
