package nz.sounie.blogmcp.catalog.adapter.out;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A {@link Pause} that records each pause instead of waiting, and can act during one. */
final class RecordingPause implements Pause {

  private final List<Duration> pauses = new CopyOnWriteArrayList<>();
  private final Runnable duringPause;

  RecordingPause() {
    this(() -> {});
  }

  /** Runs {@code duringPause} inside every pause, e.g. to request a stop. */
  RecordingPause(Runnable duringPause) {
    this.duringPause = duringPause;
  }

  @Override
  public void pause(Duration duration) {
    pauses.add(duration);
    duringPause.run();
  }

  List<Duration> pauses() {
    return List.copyOf(pauses);
  }
}
