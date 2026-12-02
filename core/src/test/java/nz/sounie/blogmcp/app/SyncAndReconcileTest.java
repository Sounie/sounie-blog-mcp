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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * AC-APP-10, AC-APP-50: the startup run reconciles, syncs in the startup mode, then reconciles;
 * every later run syncs INCREMENTAL, then reconciles. Failures are logged and never stop later
 * steps or runs. AC-APP-71: an {@code Error} is escalated, then contained the same way.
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
