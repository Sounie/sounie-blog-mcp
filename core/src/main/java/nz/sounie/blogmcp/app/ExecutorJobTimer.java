package nz.sounie.blogmcp.app;

import java.time.Duration;
import java.util.concurrent.Executors;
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

  @Override
  public void runOnce(Runnable task) {
    throw new UnsupportedOperationException("not implemented yet: phase 6, AC-APP-78");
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
