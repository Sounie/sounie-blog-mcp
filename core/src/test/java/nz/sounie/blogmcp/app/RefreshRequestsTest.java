package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import nz.sounie.blogmcp.catalog.application.SyncMode;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.catalog.domain.site.SyncInterval;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-75: many requests hand at most one refresh to the job timer, and every run counts as the
 * last one. A recording fake of our {@link JobTimer} port holds tasks without running them; a
 * settable clock passes time. The coalescing rules themselves are tested on {@link RefreshState}
 * (AC-APP-74); this tests the atomic hand-over and the wiring to the timer and the job.
 */
class RefreshRequestsTest {

  private static final int THREADS = 8;
  private static final int CALLS_PER_THREAD = 10;
  private static final long WAIT_SECONDS = 5;

  private final SettableClock clock = new SettableClock(at("10:00"));
  private final RecordingJobTimer timer = new RecordingJobTimer();
  private final StopRequest stop = new StopRequest();
  private final List<String> steps = new CopyOnWriteArrayList<>();
  private final List<SyncStop> refreshStops = new CopyOnWriteArrayList<>();
  private final PrintStream errors =
      new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

  private static Instant at(String time) {
    return Instant.parse("2026-12-03T" + time + ":00Z");
  }

  private SyncAndReconcile job() {
    return new SyncAndReconcile(
        mode -> steps.add("sync " + mode),
        timebox -> {
          steps.add("refresh");
          refreshStops.add(timebox);
        },
        () -> steps.add("reconcile"),
        SyncMode.INCREMENTAL,
        stop,
        error -> {},
        errors);
  }

  /** Constructed at whatever the clock reads now. */
  private RefreshRequests refreshRequests() {
    return new RefreshRequests(job(), timer, clock, stop);
  }

  @Test
  @DisplayName("AC-APP-75: a request in the first 5 minutes is covered by the startup run")
  void a_request_soon_after_construction_hands_over_nothing() {
    RefreshRequests requests = refreshRequests();
    clock.set(at("10:01"));

    requests.request();

    assertThat(timer.onceTasks()).isEmpty();
  }

  @Test
  @DisplayName(
      "AC-APP-75: 80 concurrent requests hand exactly one task to the timer, without waiting for it")
  void concurrent_requests_hand_over_exactly_one_task() throws Exception {
    RefreshRequests requests = refreshRequests();
    clock.set(at("10:05"));

    requestConcurrently(requests);

    assertThat(timer.onceTasks()).as("tasks handed to runOnce").hasSize(1);
    assertThat(steps).as("the task has not run: the timer holds it").isEmpty();
  }

  @Test
  @DisplayName(
      "AC-APP-75: once the handed-over refresh starts, the next is accepted 5 minutes after that")
  void the_refresh_starting_counts_as_the_last_run() throws Exception {
    RefreshRequests requests = refreshRequests();
    clock.set(at("10:05"));
    requestConcurrently(requests);
    Runnable refresh = timer.onceTasks().getFirst();

    clock.set(at("10:06"));
    refresh.run();
    clock.set(at("10:10"));
    requests.request();

    assertThat(timer.onceTasks()).as("tasks after a request at 10:10").hasSize(1);
    assertThat(steps)
        .as("the task ran the job's refresh, and only that")
        .containsExactly("refresh");
    assertThat(refreshStops).singleElement().isInstanceOf(RefreshTimebox.class);

    clock.set(at("10:11"));
    requests.request();

    assertThat(timer.onceTasks()).as("tasks after a request at 10:11").hasSize(2);
  }

  @Test
  @DisplayName("AC-APP-75: a scheduled run's start counts as the last run")
  void a_scheduled_run_counts_as_the_last_run() {
    RefreshRequests requests = refreshRequests();
    requests.schedule(SyncInterval.DEFAULT);
    assertThat(timer.requests())
        .singleElement()
        .satisfies(r -> assertThat(r.delay()).isEqualTo(SyncInterval.DEFAULT.value()));
    Runnable scheduledJob = timer.requests().getFirst().job();

    clock.set(at("10:20"));
    scheduledJob.run();
    clock.set(at("10:24"));
    requests.request();

    assertThat(steps)
        .as("the wrapped job ran the startup run")
        .containsExactly("reconcile", "sync INCREMENTAL", "reconcile");
    assertThat(timer.onceTasks()).as("tasks after a request at 10:24").isEmpty();

    clock.set(at("10:25"));
    requests.request();

    assertThat(timer.onceTasks()).as("tasks after a request at 10:25").hasSize(1);
  }

  /**
   * {@value #THREADS} threads call {@code request()} {@value #CALLS_PER_THREAD} times each,
   * released together; every call must return within the bound (none waits for the refresh).
   */
  private static void requestConcurrently(RefreshRequests requests) throws Exception {
    ExecutorService threads = Executors.newFixedThreadPool(THREADS);
    try {
      CountDownLatch ready = new CountDownLatch(THREADS);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<?>> callers =
          IntStream.range(0, THREADS)
              .<Future<?>>mapToObj(
                  i ->
                      threads.submit(
                          () -> {
                            ready.countDown();
                            go.await(WAIT_SECONDS, TimeUnit.SECONDS);
                            IntStream.range(0, CALLS_PER_THREAD).forEach(n -> requests.request());
                            return null;
                          }))
              .toList();
      assertThat(ready.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("callers ready").isTrue();
      go.countDown();
      for (Future<?> caller : callers) {
        caller.get(WAIT_SECONDS, TimeUnit.SECONDS);
      }
    } finally {
      threads.shutdownNow();
    }
  }
}
