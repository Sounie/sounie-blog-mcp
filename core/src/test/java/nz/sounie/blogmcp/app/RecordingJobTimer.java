package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Fake of our {@link JobTimer} port: records each request, each one-off task and each wait, and
 * runs nothing by itself. A wait answers {@link JobStop#STOPPED} unless told otherwise.
 */
final class RecordingJobTimer implements JobTimer {

  record Request(Duration delay, Runnable job) {}

  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final List<Duration> waits = new CopyOnWriteArrayList<>();
  private final List<Runnable> onceTasks = new CopyOnWriteArrayList<>();
  private volatile Function<Duration, JobStop> onAwaitStopped = bound -> JobStop.STOPPED;

  @Override
  public void runNowThenEvery(Duration delay, Runnable job) {
    requests.add(new Request(delay, job));
  }

  /** Holds the task without running it; see {@link #onceTasks()}. */
  @Override
  public void runOnce(Runnable task) {
    onceTasks.add(task);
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

  /** Every task handed to {@link #runOnce}, in order; none of them has been run. */
  List<Runnable> onceTasks() {
    return List.copyOf(onceTasks);
  }

  /** The bound of each {@link #awaitStopped} call, in order. */
  List<Duration> waits() {
    return List.copyOf(waits);
  }
}
