package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The production {@link JobTimer}: one daemon thread, fixed delay. It never interrupts a run: an
 * interrupt can abort an NIO file write half-way (app.md 3.10).
 */
public final class ExecutorJobTimer implements JobTimer, AutoCloseable {

  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("sync-and-reconcile").factory());

  @Override
  public void runNowThenEvery(Duration delay, Runnable job) {
    executor.scheduleWithFixedDelay(job, 0, delay.toNanos(), TimeUnit.NANOSECONDS);
  }

  /**
   * Queues the task on the job's single thread, behind anything already due, so it never overlaps a
   * run and keeps submission order. Once the timer is stopping the executor rejects it, and the
   * task is dropped (app.md 3.12).
   */
  @Override
  public void runOnce(Runnable task) {
    try {
      executor.execute(task);
    } catch (RejectedExecutionException stopping) {
      // Dropped by design: nothing should start once the timer is stopping.
    }
  }

  /**
   * Cancels the periodic run, lets the running one return, and waits up to the bound for it. A run
   * that outlives the bound ends with the process, because its thread is a daemon.
   */
  @Override
  public JobStop awaitStopped(Duration bound) {
    executor.shutdown();
    try {
      return executor.awaitTermination(bound.toNanos(), TimeUnit.NANOSECONDS)
          ? JobStop.STOPPED
          : JobStop.STILL_RUNNING;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return JobStop.STILL_RUNNING;
    }
  }

  /** Starts no further run; the running one, if any, is not interrupted. */
  @Override
  public void close() {
    executor.shutdown();
  }
}
