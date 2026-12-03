package nz.sounie.blogmcp.catalog.adapter.out;

import java.util.List;
import java.util.function.Supplier;

/**
 * Supplies scripted attempt outcomes in order and counts the calls. An optional action runs during
 * each attempt, e.g. to request a stop while the attempt is in flight.
 */
final class ScriptedAttempts implements Supplier<AttemptOutcome> {

  private final List<AttemptOutcome> outcomes;
  private final Runnable duringAttempt;
  private int calls;

  private ScriptedAttempts(List<AttemptOutcome> outcomes, Runnable duringAttempt) {
    this.outcomes = outcomes;
    this.duringAttempt = duringAttempt;
  }

  static ScriptedAttempts of(AttemptOutcome... outcomes) {
    return new ScriptedAttempts(List.of(outcomes), () -> {});
  }

  /** Like {@link #of}, running {@code duringAttempt} inside every attempt. */
  static ScriptedAttempts during(Runnable duringAttempt, AttemptOutcome... outcomes) {
    return new ScriptedAttempts(List.of(outcomes), duringAttempt);
  }

  @Override
  public AttemptOutcome get() {
    if (calls >= outcomes.size()) {
      throw new AssertionError("No scripted outcome for attempt " + (calls + 1));
    }
    duringAttempt.run();
    return outcomes.get(calls++);
  }

  int calls() {
    return calls;
  }
}
