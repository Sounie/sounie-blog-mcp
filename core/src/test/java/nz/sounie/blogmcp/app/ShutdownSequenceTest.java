package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import nz.sounie.blogmcp.search.application.embedding.spi.EmbedderShutdown;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-67: the shutdown sequence runs once, in order, and every wait is bounded. Fakes of our own
 * ports only: the {@link JobTimer}, the server closer and the embedding provider SPI.
 */
class ShutdownSequenceTest {

  private final List<String> steps = new CopyOnWriteArrayList<>();
  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private final PrintStream errors = new PrintStream(stderr, true, StandardCharsets.UTF_8);
  private final StopRequest stop = new StopRequest();
  private final RecordingJobTimer timer =
      new RecordingJobTimer()
          .onAwaitStopped(
              bound -> {
                steps.add("job awaited " + bound + ", stop requested: " + stop.stopRequested());
                return JobStop.STOPPED;
              });
  private final DrainingProvider provider = new DrainingProvider(steps);
  private Runnable closeServer = () -> steps.add("server closed");

  /** A fake of our own provider SPI that records each shutdown and its wait. */
  static final class DrainingProvider extends EmbeddingProviderDiscoveryTest.TestProvider {
    private final List<String> steps;

    DrainingProvider(List<String> steps) {
      this.steps = steps;
    }

    @Override
    public EmbedderShutdown shutDown(Duration maxWait) {
      steps.add("embedder drained " + maxWait);
      return EmbedderShutdown.DRAINED;
    }
  }

  private ShutdownSequence sequence() {
    return new ShutdownSequence(
        stop, timer, closeServer, new ShutdownDrain(provider, errors), errors);
  }

  private String stderr() {
    return stderr.toString(StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName(
      "AC-APP-67: stop requested, job awaited 10 s, server closed, embedder drained 5 s, in order")
  void runs_every_step_once_in_order() {
    sequence().run();

    assertThat(steps)
        .containsExactly(
            "job awaited PT10S, stop requested: true", "server closed", "embedder drained PT5S");
    assertThat(ShutdownSequence.JOB_WAIT).isEqualTo(Duration.ofSeconds(10));
    assertThat(ShutdownSequence.MAX_TOTAL).isEqualTo(Duration.ofSeconds(20));
  }

  @Test
  @DisplayName(
      "AC-APP-67: a second caller runs no step again and returns only after the first run finishes")
  void a_second_caller_waits_for_the_first_run() throws Exception {
    CountDownLatch closing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    closeServer =
        () -> {
          steps.add("server closed");
          closing.countDown();
          awaitQuietly(release);
        };
    ShutdownSequence sequence = sequence();

    CompletableFuture<Void> first = CompletableFuture.runAsync(sequence::run, daemon());
    assertThat(closing.await(5, TimeUnit.SECONDS)).as("the first run is closing").isTrue();
    CompletableFuture<Void> second = CompletableFuture.runAsync(sequence::run, daemon());
    Thread.sleep(200);

    assertThat(second).as("the second caller, while the first is still running").isNotDone();

    release.countDown();
    first.get(5, TimeUnit.SECONDS);
    second.get(5, TimeUnit.SECONDS);

    assertThat(steps)
        .containsExactly(
            "job awaited PT10S, stop requested: true", "server closed", "embedder drained PT5S");
  }

  @Test
  @DisplayName(
      "AC-APP-67: a job still running writes one line, and the server is still closed and the"
          + " embedder still drained")
  void a_job_still_running_writes_one_line_and_the_sequence_continues() {
    timer.onAwaitStopped(bound -> JobStop.STILL_RUNNING);

    sequence().run();

    assertThat(stderr().lines().toList()).singleElement(InstanceOfAssertFactories.STRING);
    assertThat(steps).containsExactly("server closed", "embedder drained PT5S");
    assertThat(timer.waits()).containsExactly(ShutdownSequence.JOB_WAIT);
  }

  private static Executor daemon() {
    return command -> Thread.ofPlatform().daemon().start(command);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
