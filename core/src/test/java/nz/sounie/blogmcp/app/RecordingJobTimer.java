package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Fake of our {@link JobTimer} port: records each request and each wait, and runs nothing by
 * itself. A wait answers {@link JobStop#STOPPED} unless told otherwise.
 */
final class RecordingJobTimer implements JobTimer {

  record Request(Duration delay, Runnable job) {}

  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final List<Duration> waits = new CopyOnWriteArrayList<>();
  private volatile Function<Duration, JobStop> onAwaitStopped = bound -> JobStop.STOPPED;

  @Override
  public void runNowThenEvery(Duration delay, Runnable job) {
    requests.add(new Request(delay, job));
  }

  @Override
  public JobStop awaitStopped(Duration bound) {
    waits.add(bound);
    return onAwaitStopped.apply(bound);
  }

  /** What each wait does and answers, given its bound. */
  RecordingJobTimer onAwaitStopped(Function<Duration, JobStop> answer) {
    this.onAwaitStopped = answer;
    return this;
  }

  List<Request> requests() {
    return List.copyOf(requests);
  }

  /** The bound of each {@link #awaitStopped} call, in order. */
  List<Duration> waits() {
    return List.copyOf(waits);
  }
}
