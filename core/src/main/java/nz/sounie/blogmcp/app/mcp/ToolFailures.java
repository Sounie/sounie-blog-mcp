package nz.sounie.blogmcp.app.mcp;

import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import nz.sounie.blogmcp.catalog.domain.post.InvalidPostReference;
import nz.sounie.blogmcp.search.domain.embedding.EmbedderUnavailable;
import nz.sounie.blogmcp.search.domain.image.InvalidImageQuery;
import nz.sounie.blogmcp.search.domain.query.InvalidSearchQuery;

/**
 * The only {@code catch} in the tool path: a rule table from exception type to a {@link
 * ToolOutcome.Failed} message (first match wins), so a tool can never crash the server.
 */
public final class ToolFailures {

  static final String MODEL_FAILED =
      "search is temporarily unavailable because the local model failed";
  static final String UNEXPECTED =
      "The tool failed unexpectedly. The details are in the server log; please try again.";

  private final PrintStream errors;
  private final Consumer<Throwable> escalation;
  private final List<Rule> rules;

  /** With no escalation: failures are only turned into tool errors (the rule-table tests). */
  public ToolFailures(PrintStream errors) {
    this(errors, error -> {});
  }

  /**
   * As above, handing whatever a call throws to the error escalation before anything is logged
   * (app.md 3.11).
   */
  public ToolFailures(PrintStream errors, Consumer<Throwable> escalation) {
    this.errors = Objects.requireNonNull(errors, "errors");
    this.escalation = Objects.requireNonNull(escalation, "escalation");
    this.rules =
        List.of(
            new Rule(InvalidToolArgument.class, ToolFailures::ownMessage),
            new Rule(InvalidSearchQuery.class, ToolFailures::ownMessage),
            new Rule(InvalidImageQuery.class, ToolFailures::ownMessage),
            new Rule(InvalidPostReference.class, ToolFailures::ownMessage),
            new Rule(EmbedderUnavailable.class, this::modelFailed));
  }

  /**
   * The call's outcome, or the failure it was turned into. Whatever the call throws ({@code
   * RuntimeException} or {@code Error}) is escalated before anything is logged, then turned into a
   * tool error, so nothing reaches the SDK (app.md 3.11).
   */
  public ToolOutcome guard(Supplier<ToolOutcome> call) {
    try {
      return call.get();
    } catch (RuntimeException | Error e) {
      escalation.accept(e);
      return failureFor(e);
    }
  }

  private ToolOutcome failureFor(Throwable e) {
    return rules.stream()
        .flatMap(rule -> rule.apply(e).stream())
        .findFirst()
        .orElseGet(() -> unexpected(e));
  }

  private static ToolOutcome ownMessage(Throwable e) {
    return new ToolOutcome.Failed(e.getMessage());
  }

  private ToolOutcome modelFailed(Throwable e) {
    errors.println("search: the local model failed: " + e.getMessage());
    return new ToolOutcome.Failed(MODEL_FAILED);
  }

  /**
   * The stack trace goes to the server log (stderr) only; the client gets the generic {@link
   * #UNEXPECTED} message (SpotBugs exclusion in {@code config/spotbugs/exclude.xml}).
   */
  private ToolOutcome unexpected(Throwable e) {
    errors.println("blog-mcp: a tool call failed unexpectedly");
    e.printStackTrace(errors);
    return new ToolOutcome.Failed(UNEXPECTED);
  }

  /** One row of the table: an exception type and the failure it becomes. */
  private record Rule(
      Class<? extends RuntimeException> type, Function<Throwable, ToolOutcome> outcome) {

    Optional<ToolOutcome> apply(Throwable e) {
      return Optional.of(e).filter(type::isInstance).map(outcome);
    }
  }
}
