package nz.sounie.blogmcp.search.application.embedding.spi;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import nz.sounie.blogmcp.search.domain.embedding.EmbedderUnavailable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * AC-SRCH-86: a query waiting at the model gate is served before the next indexing call, because
 * the gate is fair (first come, first served). No model: plain threads, latches, and functions that
 * record their name. A thread counts as waiting at the gate once its state is {@code WAITING} and
 * it is inside a {@code ReentrantLock} method (parked in the lock's queue), polled for at most 5 s.
 */
class ModelGateSearchPriorityTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final ModelGate gate = new ModelGate("test-model@rev");
  private final List<String> order = new CopyOnWriteArrayList<>();
  private final List<Throwable> failures = new CopyOnWriteArrayList<>();
  private final List<Thread> threads = new CopyOnWriteArrayList<>();
  private final CountDownLatch firstCallInside = new CountDownLatch(1);
  private final CountDownLatch releaseFirstCall = new CountDownLatch(1);

  @AfterEach
  void releaseEverything() {
    releaseFirstCall.countDown();
  }

  /** A gate call whose function blocks until {@link #releaseFirstCall}, then records its name. */
  private void blockingCall(String name) {
    gate.call(
        () -> {
          firstCallInside.countDown();
          awaitQuietly(releaseFirstCall);
          return order.add(name);
        });
  }

  /** A gate call whose function only records its name. */
  private void recordingCall(String name) {
    gate.call(() -> order.add(name));
  }

  private Thread start(String name, Runnable body) {
    Thread thread =
        Thread.ofPlatform()
            .daemon()
            .name(name)
            .uncaughtExceptionHandler((t, e) -> failures.add(e))
            .start(body);
    threads.add(thread);
    return thread;
  }

  /** The indexing thread: a blocked first call, followed at once by a second call. */
  private void startIndexingWithABlockedCall() throws InterruptedException {
    start(
        "indexing",
        () -> {
          blockingCall("indexing-1");
          recordingCall("indexing-2");
        });
    assertThat(firstCallInside.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the first indexing call is inside the gate")
        .isTrue();
  }

  private Thread startWaiting(String name, Runnable body) throws InterruptedException {
    Thread thread = start(name, body);
    awaitState(thread, Thread.State.WAITING);
    return thread;
  }

  /**
   * Polls, for at most 5 s, until the thread is in this state inside a {@code ReentrantLock}
   * method, i.e. queued at the gate's lock rather than waiting anywhere else.
   */
  private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
    long deadline = System.nanoTime() + BOUND.toNanos();
    while (!parkedInALock(thread, state) && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
    assertThat(parkedInALock(thread, state))
        .as("%s is %s in a lock (now %s)", thread.getName(), state, thread.getState())
        .isTrue();
  }

  private static boolean parkedInALock(Thread thread, Thread.State state) {
    return thread.getState() == state
        && Arrays.stream(thread.getStackTrace())
            .anyMatch(frame -> frame.getClassName().startsWith(ReentrantLock.class.getName()));
  }

  private void awaitAllThreads() throws InterruptedException {
    for (Thread thread : threads) {
      assertThat(thread.join(BOUND)).as("%s finished", thread.getName()).isTrue();
    }
    assertThat(failures).as("failures on the calling threads").isEmpty();
  }

  @RepeatedTest(20)
  @DisplayName("AC-SRCH-86: a waiting query is served before the indexing thread's next call")
  void a_waiting_query_goes_before_the_next_indexing_call() throws InterruptedException {
    startIndexingWithABlockedCall();
    startWaiting("query", () -> recordingCall("query"));

    releaseFirstCall.countDown();
    awaitAllThreads();

    assertThat(order).containsExactly("indexing-1", "query", "indexing-2");
  }

  @Test
  @DisplayName("AC-SRCH-86: two waiting queries are served in the order they began waiting")
  void two_waiting_queries_go_first_in_arrival_order() throws InterruptedException {
    startIndexingWithABlockedCall();
    startWaiting("query-1", () -> recordingCall("query-1"));
    startWaiting("query-2", () -> recordingCall("query-2"));

    releaseFirstCall.countDown();
    awaitAllThreads();

    assertThat(order).containsExactly("indexing-1", "query-1", "query-2", "indexing-2");
  }

  @Test
  @DisplayName(
      "AC-SRCH-86: indexing that began waiting before a query is served first (never starved)")
  void indexing_waiting_before_a_query_is_served_first() throws InterruptedException {
    start("query-1", () -> blockingCall("query-1"));
    assertThat(firstCallInside.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("query 1 is inside the gate")
        .isTrue();
    startWaiting("indexing", () -> recordingCall("indexing"));
    startWaiting("query-2", () -> recordingCall("query-2"));

    releaseFirstCall.countDown();
    awaitAllThreads();

    assertThat(order).containsExactly("query-1", "indexing", "query-2");
  }

  @Test
  @DisplayName(
      "AC-SRCH-86, AC-APP-48: on the fair gate, a call waiting when shutDown begins is refused"
          + " without running, and shutDown drains once the running call returns")
  void shutdown_on_the_fair_gate_refuses_the_waiting_call_and_drains() throws Exception {
    start("indexing", () -> blockingCall("indexing-1"));
    assertThat(firstCallInside.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the indexing call is inside the gate")
        .isTrue();
    AtomicBoolean waitingCallRan = new AtomicBoolean();
    AtomicReference<Throwable> waitingCallFailure = new AtomicReference<>();
    startWaiting(
        "query",
        () -> {
          try {
            gate.call(() -> waitingCallRan.getAndSet(true));
          } catch (EmbedderUnavailable e) {
            waitingCallFailure.set(e);
          }
        });
    AtomicReference<EmbedderShutdown> shutdown = new AtomicReference<>();
    Thread shuttingDown = start("shutdown", () -> shutdown.set(gate.shutDown(BOUND)));
    awaitState(shuttingDown, Thread.State.TIMED_WAITING);

    releaseFirstCall.countDown();
    awaitAllThreads();

    assertThat(shutdown.get()).isEqualTo(EmbedderShutdown.DRAINED);
    assertThat(waitingCallFailure.get()).isInstanceOf(EmbedderUnavailable.class);
    assertThat(waitingCallRan).as("the waiting call's function ran").isFalse();
    assertThat(order).as("calls that ran").containsExactly("indexing-1");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(BOUND.toSeconds() * 2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
