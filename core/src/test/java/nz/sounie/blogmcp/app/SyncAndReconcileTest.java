package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import nz.sounie.blogmcp.catalog.application.SyncMode;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * AC-APP-10, AC-APP-50: the startup run reconciles, syncs in the startup mode, then reconciles;
 * every later run syncs INCREMENTAL, then reconciles. Failures are logged and never stop later
 * steps or runs. AC-APP-71: an {@code Error} is escalated, then contained the same way. AC-APP-77:
 * a refresh run has one step, under its timebox, and leaves the other runs as they were.
 */
class SyncAndReconcileTest {

  private final List<String> steps = new CopyOnWriteArrayList<>();
  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private final PrintStream errors = new PrintStream(stderr, true, StandardCharsets.UTF_8);
  private final AtomicInteger reconcileCalls = new AtomicInteger();
  private RuntimeException syncFailure;
  private RuntimeException reconcileFailure;
  private int failingReconcileCall;

  private SyncAndReconcile jobStartingIn(SyncMode firstRunMode) {
    return new SyncAndReconcile(
        mode -> {
          steps.add("sync " + mode);
          if (syncFailure != null) {
            throw syncFailure;
          }
        },
        () -> {
          steps.add("reconcile");
          int call = reconcileCalls.incrementAndGet();
          if (reconcileFailure != null
              && (failingReconcileCall == 0 || failingReconcileCall == call)) {
            throw reconcileFailure;
          }
        },
        firstRunMode,
        errors);
  }

  private String stderr() {
    return stderr.toString(StandardCharsets.UTF_8);
  }

  @ParameterizedTest
  @EnumSource(SyncMode.class)
  @DisplayName(
      "AC-APP-50, AC-APP-9: the startup run reconciles, syncs in the startup mode, then reconciles;"
          + " the next run syncs INCREMENTAL, then reconciles")
  void the_startup_run_opens_with_a_reconcile_and_later_runs_are_scheduled(SyncMode startupMode) {
    SyncAndReconcile job = jobStartingIn(startupMode);

    job.run();
    job.run();

    assertThat(steps)
        .containsExactly(
            "reconcile", "sync " + startupMode, "reconcile", "sync INCREMENTAL", "reconcile");
  }

  @Test
  @DisplayName(
      "AC-APP-50: a failing startup reconcile is logged, and the sync and second reconcile still run")
  void a_failing_startup_reconcile_is_logged_and_the_run_continues() {
    reconcileFailure = new IllegalStateException("index unreadable");
    failingReconcileCall = 1;
    SyncAndReconcile job = jobStartingIn(SyncMode.INCREMENTAL);

    assertThatCode(job::run).doesNotThrowAnyException();

    assertThat(steps).containsExactly("reconcile", "sync INCREMENTAL", "reconcile");
    assertThat(stderr()).contains("index unreadable");
  }

  @Test
  @DisplayName("AC-APP-65: a stop requested during the startup reconcile starts no later step")
  void a_stop_requested_during_a_step_starts_no_later_step() {
    StopRequest stop = new StopRequest();
    SyncAndReconcile job =
        new SyncAndReconcile(
            mode -> steps.add("sync " + mode),
            () -> {
              steps.add("reconcile");
              stop.request();
            },
            SyncMode.INCREMENTAL,
            stop,
            errors);

    job.run();

    assertThat(steps).containsExactly("reconcile");
    assertThat(stderr()).isEmpty();
  }

  @Test
  @DisplayName("AC-APP-10: a failing sync is logged, and the reconcile still runs")
  void a_failing_sync_is_logged_and_the_reconcile_still_runs() {
    syncFailure = new IllegalStateException("site down");
    SyncAndReconcile job = jobStartingIn(SyncMode.INCREMENTAL);

    job.run();
    assertThatCode(job::run).doesNotThrowAnyException();

    assertThat(steps)
        .containsExactly(
            "reconcile", "sync INCREMENTAL", "reconcile", "sync INCREMENTAL", "reconcile");
    assertThat(stderr()).contains("site down");
  }

  /** What the escalation was handed, and what stderr held at that moment. */
  private record Escalated(Throwable error, String stderrAtThatMoment) {}

  private SyncAndReconcile jobWithEscalation(
      Consumer<SyncMode> sync, Consumer<Throwable> escalation) {
    return new SyncAndReconcile(
        sync,
        () -> steps.add("reconcile"),
        SyncMode.INCREMENTAL,
        new StopRequest(),
        escalation,
        errors);
  }

  @Test
  @DisplayName(
      "AC-APP-71: an Error in the sync step is escalated, then logged, and the reconcile still runs")
  void an_error_in_a_step_is_escalated_then_logged_and_the_next_step_runs() {
    List<Escalated> escalated = new CopyOnWriteArrayList<>();
    NoClassDefFoundError error = new NoClassDefFoundError("x/Y");
    AtomicBoolean failing = new AtomicBoolean();
    SyncAndReconcile job =
        jobWithEscalation(
            mode -> {
              steps.add("sync " + mode);
              if (failing.get()) {
                throw error;
              }
            },
            thrown -> escalated.add(new Escalated(thrown, stderr())));
    job.run();
    failing.set(true);

    assertThatCode(job::run).doesNotThrowAnyException();

    assertThat(steps)
        .containsExactly(
            "reconcile", "sync INCREMENTAL", "reconcile", "sync INCREMENTAL", "reconcile");
    assertThat(stderr().lines())
        .singleElement()
        .asString()
        .contains("sync step failed")
        .contains("NoClassDefFoundError")
        .contains("x/Y");
    assertThat(escalated)
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.error()).isSameAs(error);
              assertThat(e.stderrAtThatMoment()).as("stderr when escalated").isEmpty();
            });
  }

  @Test
  @DisplayName("AC-APP-71: a fatal error in a step ends the session with FATAL_ERROR and is logged")
  void a_fatal_error_in_a_step_ends_the_session_and_is_logged() throws InterruptedException {
    SessionEnd session = new SessionEnd();
    SyncAndReconcile job =
        jobWithEscalation(
            mode -> {
              throw new OutOfMemoryError("simulated");
            },
            ErrorSeverity.escalationTo(session));

    assertThatCode(job::run).doesNotThrowAnyException();

    assertThat(SessionEnds.within(Duration.ofSeconds(5), session))
        .contains(ExitTrigger.FATAL_ERROR);
    assertThat(stderr()).contains("sync step failed").contains("OutOfMemoryError: simulated");
  }

  @Test
  @DisplayName(
      "AC-APP-71: with the real timer, an Error in a run's sync step does not cancel the schedule")
  void an_error_in_a_run_does_not_cancel_the_schedule() throws InterruptedException {
    AtomicInteger syncCalls = new AtomicInteger();
    CountDownLatch secondSync = new CountDownLatch(2);
    SyncAndReconcile job =
        jobWithEscalation(
            mode -> {
              secondSync.countDown();
              if (syncCalls.incrementAndGet() == 1) {
                throw new NoClassDefFoundError("x/Y");
              }
            },
            error -> {});

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(Duration.ofMillis(50), job);

      assertThat(secondSync.await(5, TimeUnit.SECONDS))
          .as("a second run called the sync step again; sync calls: %s", syncCalls)
          .isTrue();
    }
  }

  /** A job whose refresh step records the stop it was given, and fails if told to. */
  private SyncAndReconcile jobWithRefresh(
      StopRequest stop,
      Consumer<Throwable> escalation,
      List<SyncStop> refreshStops,
      Error failure) {
    return new SyncAndReconcile(
        mode -> steps.add("sync " + mode),
        timebox -> {
          steps.add("refresh");
          refreshStops.add(timebox);
          if (failure != null) {
            throw failure;
          }
        },
        () -> steps.add("reconcile"),
        SyncMode.RECONCILE,
        stop,
        escalation,
        errors);
  }

  @Test
  @DisplayName(
      "AC-APP-77: a refresh runs only the refresh step, with its timebox, and leaves the startup"
          + " and scheduled runs as they were")
  void a_refresh_runs_one_step_and_leaves_the_other_runs_as_they_were() {
    List<SyncStop> refreshStops = new CopyOnWriteArrayList<>();
    SyncStop timebox = () -> false;
    SyncAndReconcile job = jobWithRefresh(new StopRequest(), error -> {}, refreshStops, null);

    job.refresh(timebox);

    assertThat(steps).as("after the refresh").containsExactly("refresh");
    assertThat(refreshStops).singleElement().isSameAs(timebox);

    job.run();
    job.run();

    assertThat(steps)
        .as("the refresh, then the startup run, then a scheduled run")
        .containsExactly(
            "refresh", "reconcile", "sync RECONCILE", "reconcile", "sync INCREMENTAL", "reconcile");
  }

  @Test
  @DisplayName(
      "AC-APP-77: an Error in the refresh step is escalated, logged naming the refresh step, and"
          + " the next run still runs")
  void an_error_in_the_refresh_step_is_escalated_logged_and_contained() {
    List<Throwable> escalated = new CopyOnWriteArrayList<>();
    NoClassDefFoundError error = new NoClassDefFoundError("x/Y");
    SyncAndReconcile job =
        jobWithRefresh(new StopRequest(), escalated::add, new CopyOnWriteArrayList<>(), error);

    assertThatCode(() -> job.refresh(() -> false)).doesNotThrowAnyException();
    job.run();

    assertThat(escalated).singleElement().isSameAs(error);
    assertThat(stderr().lines())
        .singleElement()
        .asString()
        .contains("refresh step failed")
        .contains("NoClassDefFoundError");
    assertThat(steps).containsExactly("refresh", "reconcile", "sync RECONCILE", "reconcile");
  }

  @Test
  @DisplayName("AC-APP-77: once the app's stop is requested, a refresh does nothing")
  void a_refresh_after_the_stop_request_does_nothing() {
    StopRequest stop = new StopRequest();
    stop.request();
    List<SyncStop> refreshStops = new CopyOnWriteArrayList<>();
    SyncAndReconcile job = jobWithRefresh(stop, error -> {}, refreshStops, null);

    job.refresh(() -> false);

    assertThat(steps).isEmpty();
    assertThat(refreshStops).isEmpty();
    assertThat(stderr()).isEmpty();
  }

  @Test
  @DisplayName("AC-APP-10: a failing reconcile is logged, and the next run still happens")
  void a_failing_reconcile_is_logged_and_does_not_stop_later_runs() {
    reconcileFailure = new IllegalStateException("index broken");
    SyncAndReconcile job = jobStartingIn(SyncMode.INCREMENTAL);

    assertThatCode(job::run).doesNotThrowAnyException();
    assertThatCode(job::run).doesNotThrowAnyException();
    reconcileFailure = null;
    job.run();

    assertThat(steps)
        .containsExactly(
            "reconcile",
            "sync INCREMENTAL",
            "reconcile",
            "sync INCREMENTAL",
            "reconcile",
            "sync INCREMENTAL",
            "reconcile");
    assertThat(stderr()).contains("index broken");
  }
}
