package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-10: the production timer runs at once, then with a fixed delay, never overlapping.
 * AC-APP-66: it waits for the running run without interrupting it. AC-APP-78: a one-off task waits
 * for the run in progress, never overlaps it, and is ignored once the timer stops.
 */
class ExecutorJobTimerTest {

  private record Run(long startNanos, long endNanos, boolean daemon) {}

  @Test
  @DisplayName("AC-APP-10: a run longer than the interval never overlaps the next")
  void runs_now_then_with_a_fixed_delay_without_overlap() throws InterruptedException {
    List<Run> runs = new CopyOnWriteArrayList<>();
    CountDownLatch threeRuns = new CountDownLatch(3);
    Duration delay = Duration.ofMillis(20);
    long scheduledAt = System.nanoTime();

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(
          delay,
          () -> {
            long start = System.nanoTime();
            sleep(Duration.ofMillis(60)); // longer than the delay
            runs.add(new Run(start, System.nanoTime(), Thread.currentThread().isDaemon()));
            threeRuns.countDown();
          });

      assertThat(threeRuns.await(5, TimeUnit.SECONDS)).as("three runs").isTrue();
    }

    assertThat(runs.getFirst().startNanos() - scheduledAt)
        .as("the first run starts at once")
        .isLessThan(Duration.ofMillis(500).toNanos());
    for (int i = 1; i < 3; i++) {
      assertThat(runs.get(i).startNanos() - runs.get(i - 1).endNanos())
          .as("gap between run %d's end and run %d's start", i - 1, i)
          .isGreaterThanOrEqualTo(delay.toNanos());
    }
    assertThat(runs).allMatch(Run::daemon, "runs on a daemon thread");
  }

  @Test
  @DisplayName(
      "AC-APP-66: awaitStopped waits for the running run without interrupting it, and starts no"
          + " further run")
  void awaits_the_running_run_without_interrupting_it() throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    AtomicInteger runs = new AtomicInteger();
    AtomicLong returnedAt = new AtomicLong();
    AtomicBoolean interrupted = new AtomicBoolean();

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(
          Duration.ofMillis(10),
          () -> {
            runs.incrementAndGet();
            started.countDown();
            try {
              Thread.sleep(200);
            } catch (InterruptedException e) {
              interrupted.set(true);
            }
            interrupted.compareAndSet(false, Thread.currentThread().isInterrupted());
            returnedAt.set(System.nanoTime());
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).as("the run started").isTrue();

      JobStop stop = timer.awaitStopped(Duration.ofSeconds(2));
      long awaitedAt = System.nanoTime();

      assertThat(stop).isEqualTo(JobStop.STOPPED);
      assertThat(returnedAt.get())
          .as("the run returned before awaitStopped did")
          .isPositive()
          .isLessThanOrEqualTo(awaitedAt);
      assertThat(interrupted).as("the run's thread was interrupted").isFalse();
      Thread.sleep(100);
      assertThat(runs).as("runs started").hasValue(1);
    }
  }

  @Test
  @DisplayName("AC-APP-66: a run that outlives the bound gives STILL_RUNNING once the bound passes")
  void a_run_that_outlives_the_bound_is_still_running() throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Duration bound = Duration.ofMillis(100);

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(
          Duration.ofHours(1),
          () -> {
            started.countDown();
            awaitQuietly(release);
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).as("the run started").isTrue();
      long before = System.nanoTime();

      JobStop stop = timer.awaitStopped(bound);

      assertThat(stop).isEqualTo(JobStop.STILL_RUNNING);
      assertThat(System.nanoTime() - before).isGreaterThanOrEqualTo(bound.toNanos());
    } finally {
      release.countDown();
    }
  }

  @Test
  @DisplayName("AC-APP-66: between runs, awaitStopped gives STOPPED at once")
  void between_runs_it_is_stopped_at_once() throws InterruptedException {
    CountDownLatch firstRunDone = new CountDownLatch(1);

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(Duration.ofHours(1), firstRunDone::countDown);
      assertThat(firstRunDone.await(5, TimeUnit.SECONDS)).as("the first run").isTrue();
      long before = System.nanoTime();

      JobStop stop = timer.awaitStopped(Duration.ofSeconds(2));

      assertThat(stop).isEqualTo(JobStop.STOPPED);
      assertThat(System.nanoTime() - before)
          .as("returned at once")
          .isLessThan(Duration.ofSeconds(1).toNanos());
    }
  }

  @Test
  @DisplayName(
      "AC-APP-78: a one-off task waits for the run in progress, then runs after it on the same"
          + " thread")
  void a_one_off_task_waits_for_the_run_in_progress() throws InterruptedException {
    CountDownLatch runStarted = new CountDownLatch(1);
    CountDownLatch releaseRun = new CountDownLatch(1);
    CountDownLatch taskRan = new CountDownLatch(1);
    AtomicBoolean runReturned = new AtomicBoolean();
    AtomicBoolean runHadReturnedWhenTaskStarted = new AtomicBoolean();
    AtomicReference<Thread> runThread = new AtomicReference<>();
    AtomicReference<Thread> taskThread = new AtomicReference<>();

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(
          Duration.ofHours(1),
          () -> {
            runThread.set(Thread.currentThread());
            runStarted.countDown();
            awaitQuietly(releaseRun);
            runReturned.set(true);
          });
      assertThat(runStarted.await(5, TimeUnit.SECONDS)).as("the run started").isTrue();
      long before = System.nanoTime();

      timer.runOnce(
          () -> {
            runHadReturnedWhenTaskStarted.set(runReturned.get());
            taskThread.set(Thread.currentThread());
            taskRan.countDown();
          });

      assertThat(System.nanoTime() - before)
          .as("runOnce returned at once")
          .isLessThan(Duration.ofSeconds(1).toNanos());
      assertThat(taskRan.await(200, TimeUnit.MILLISECONDS))
          .as("the task started while the run was in progress")
          .isFalse();

      releaseRun.countDown();

      assertThat(taskRan.await(5, TimeUnit.SECONDS)).as("the task ran").isTrue();
      assertThat(runHadReturnedWhenTaskStarted).as("the run had returned").isTrue();
      assertThat(taskThread.get()).as("the task's thread").isSameAs(runThread.get());
    } finally {
      releaseRun.countDown();
    }
  }

  @Test
  @DisplayName("AC-APP-78: once the timer has stopped, a one-off task is ignored without throwing")
  void a_one_off_task_after_the_timer_stopped_is_ignored() throws InterruptedException {
    CountDownLatch firstRunDone = new CountDownLatch(1);
    CountDownLatch taskRan = new CountDownLatch(1);

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(Duration.ofHours(1), firstRunDone::countDown);
      assertThat(firstRunDone.await(5, TimeUnit.SECONDS)).as("the first run").isTrue();
      assertThat(timer.awaitStopped(Duration.ofSeconds(1))).isEqualTo(JobStop.STOPPED);

      assertThatCode(() -> timer.runOnce(taskRan::countDown)).doesNotThrowAnyException();

      assertThat(taskRan.await(500, TimeUnit.MILLISECONDS)).as("the task ran").isFalse();
    }
  }

  @Test
  @DisplayName("AC-APP-78: a one-off task leaves the fixed-delay schedule running")
  void a_one_off_task_leaves_the_schedule_running() throws InterruptedException {
    CountDownLatch taskRan = new CountDownLatch(1);
    CountDownLatch twoRunsAfterTheTask = new CountDownLatch(2);

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(
          Duration.ofMillis(50),
          () -> {
            if (taskRan.getCount() == 0) {
              twoRunsAfterTheTask.countDown();
            }
          });
      timer.runOnce(taskRan::countDown);
      assertThat(taskRan.await(5, TimeUnit.SECONDS)).as("the task ran").isTrue();

      assertThat(twoRunsAfterTheTask.await(5, TimeUnit.SECONDS))
          .as("the job ran twice more after the task")
          .isTrue();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleep(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
