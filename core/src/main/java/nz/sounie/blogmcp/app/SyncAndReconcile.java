package nz.sounie.blogmcp.app;

import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import nz.sounie.blogmcp.catalog.adapter.out.StorageHealth;
import nz.sounie.blogmcp.catalog.application.SyncMode;
import nz.sounie.blogmcp.catalog.application.SyncStop;

/**
 * One background run of steps, in sequence on one thread (app.md 3.4). The startup run reconciles,
 * syncs in the startup mode, then reconciles; every later (scheduled) run syncs {@code
 * INCREMENTAL}, then reconciles. A refresh run (app.md 3.12) is one refresh step, on request, and
 * leaves that order unchanged. Each step's failure ({@code RuntimeException} or {@code Error}) is
 * caught, escalated and logged, and the next step still runs (app.md 3.11).
 */
public final class SyncAndReconcile implements Runnable {

  /** A named step of a run. */
  private record Step(String name, Runnable action) {}

  private final StopRequest stop;
  private final PrintStream errors;
  private final Consumer<Throwable> escalation;
  private final Consumer<SyncStop> refresh;
  private final List<Step> scheduledRun;
  private final AtomicReference<List<Step>> nextRun;

  /**
   * @param sync the sync step, given the mode ({@code SyncAllSites::run} in production)
   * @param reconcile the reconcile step ({@code ReconcileIndex::run} in production)
   * @param firstRunMode {@link StorageHealth#startupSyncMode()}
   */
  public SyncAndReconcile(
      Consumer<SyncMode> sync, Runnable reconcile, SyncMode firstRunMode, PrintStream errors) {
    this(sync, reconcile, firstRunMode, new StopRequest(), errors);
  }

  /**
   * As above, consulting the app's stop request between steps (app.md 3.10), with no escalation:
   * every error is only logged. Production uses the constructor below.
   *
   * @param stop consulted before each step
   */
  public SyncAndReconcile(
      Consumer<SyncMode> sync,
      Runnable reconcile,
      SyncMode firstRunMode,
      StopRequest stop,
      PrintStream errors) {
    this(sync, reconcile, firstRunMode, stop, error -> {}, errors);
  }

  /**
   * As above, handing every error a step throws to the error escalation before logging it (app.md
   * 3.11).
   *
   * @param escalation {@link ErrorSeverity#escalationTo} for the session, in production
   */
  public SyncAndReconcile(
      Consumer<SyncMode> sync,
      Runnable reconcile,
      SyncMode firstRunMode,
      StopRequest stop,
      Consumer<Throwable> escalation,
      PrintStream errors) {
    this(sync, timebox -> {}, reconcile, firstRunMode, stop, escalation, errors);
  }

  /**
   * As above, with the refresh step that {@link #refresh(SyncStop)} runs (app.md 3.12).
   *
   * @param refresh the refresh sync, given the refresh's timebox ({@code SyncAllSites::refresh}
   *     with quiet logging, in production)
   */
  public SyncAndReconcile(
      Consumer<SyncMode> sync,
      Consumer<SyncStop> refresh,
      Runnable reconcile,
      SyncMode firstRunMode,
      StopRequest stop,
      Consumer<Throwable> escalation,
      PrintStream errors) {
    Objects.requireNonNull(sync, "sync");
    this.refresh = Objects.requireNonNull(refresh, "refresh");
    this.escalation = Objects.requireNonNull(escalation, "escalation");
    Objects.requireNonNull(firstRunMode, "firstRunMode");
    Step reconcileStep = new Step("reconcile", Objects.requireNonNull(reconcile, "reconcile"));
    this.stop = Objects.requireNonNull(stop, "stop");
    this.errors = Objects.requireNonNull(errors, "errors");
    this.scheduledRun =
        List.of(new Step("sync", () -> sync.accept(SyncMode.INCREMENTAL)), reconcileStep);
    this.nextRun =
        new AtomicReference<>(
            List.of(
                reconcileStep, new Step("sync", () -> sync.accept(firstRunMode)), reconcileStep));
  }

  /**
   * A refresh run: one step, the refresh sync under the given timebox, isolated like any step, and
   * skipped once the app's stop is requested. It does not change which run {@link #run()} runs
   * next.
   */
  public void refresh(SyncStop timebox) {
    runSteps(List.of(new Step("refresh", () -> refresh.accept(timebox))));
  }

  /** Runs this run's steps in turn; once a stop is requested, no further step starts. */
  @Override
  public void run() {
    runSteps(nextRun.getAndSet(scheduledRun));
  }

  private void runSteps(List<Step> steps) {
    steps.stream().takeWhile(step -> !stop.stopRequested()).forEach(this::isolated);
  }

  /**
   * A failing step is escalated, then logged, and never stops the next step or a later run (app.md
   * 3.11). Escalating first means a second error while logging can't prevent a fatal exit.
   */
  private void isolated(Step step) {
    try {
      step.action().run();
    } catch (RuntimeException | Error e) {
      escalation.accept(e);
      errors.println("blog-mcp: the " + step.name() + " step failed: " + e);
    }
  }
}
