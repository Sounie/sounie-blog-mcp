package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AC-APP-56: the first trigger reported ends the session; later ones change nothing. */
class SessionEndTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final SessionEnd session = new SessionEnd();

  @Test
  @DisplayName("AC-APP-56: the first trigger reported wins, before and after a later report")
  void the_first_trigger_reported_wins() throws InterruptedException {
    session.report(ExitTrigger.INPUT_CLOSED);

    assertThat(SessionEnds.within(TIMEOUT, session)).contains(ExitTrigger.INPUT_CLOSED);

    session.report(ExitTrigger.READER_STOPPED);

    assertThat(SessionEnds.within(TIMEOUT, session)).contains(ExitTrigger.INPUT_CLOSED);
  }

  @Test
  @DisplayName("AC-APP-56: triggers reported at once by 8 threads give every waiter one trigger")
  void concurrent_reports_give_every_waiter_the_same_single_trigger() throws Exception {
    List<ExitTrigger> reported =
        IntStream.range(0, 8)
            .mapToObj(i -> ExitTrigger.values()[i % ExitTrigger.values().length])
            .toList();
    CountDownLatch go = new CountDownLatch(1);
    List<Thread> reporters =
        reported.stream()
            .map(
                trigger ->
                    Thread.ofPlatform()
                        .daemon()
                        .start(
                            () -> {
                              awaitQuietly(go);
                              session.report(trigger);
                            }))
            .toList();
    List<CompletableFuture<ExitTrigger>> waiters =
        IntStream.range(0, 8).mapToObj(i -> SessionEnds.awaiting(session)).toList();

    go.countDown();
    for (Thread reporter : reporters) {
      reporter.join(TIMEOUT);
    }

    List<ExitTrigger> seen =
        waiters.stream()
            .map(waiter -> waiter.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join())
            .toList();
    assertThat(seen).hasSize(8).containsOnly(seen.getFirst());
    assertThat(reported).contains(seen.getFirst());
  }

  @Test
  @DisplayName("AC-APP-56: await() blocks until the first report")
  void await_blocks_until_the_first_report() throws Exception {
    CompletableFuture<ExitTrigger> waiter = SessionEnds.awaiting(session);

    Thread.sleep(100);
    assertThat(waiter).as("still waiting before any report").isNotDone();

    session.report(ExitTrigger.PARENT_GONE);

    assertThat(waiter.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
        .isEqualTo(ExitTrigger.PARENT_GONE);
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
