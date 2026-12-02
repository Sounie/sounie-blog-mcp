package nz.sounie.blogmcp.app;

import java.util.function.Consumer;

/**
 * Whether a caught error is fatal (app.md 3.11, ADR 0013): a {@link VirtualMachineError} is {@link
 * #FATAL}; anything else is {@link #CONTAINED}. Only the thrown type counts, not its causes.
 */
public enum ErrorSeverity {
  /** The JVM is broken or out of resources: the session ends with {@code FATAL_ERROR}. */
  FATAL(session -> session.report(ExitTrigger.FATAL_ERROR)),
  /** Logged by the containing code; nothing more happens. */
  CONTAINED(session -> {});

  private final Consumer<SessionEnd> escalation;

  ErrorSeverity(Consumer<SessionEnd> escalation) {
    this.escalation = escalation;
  }

  /** The severity of the thrown object, by its own type only. */
  public static ErrorSeverity of(Throwable thrown) {
    return thrown instanceof VirtualMachineError ? FATAL : CONTAINED;
  }

  /** Reports {@code FATAL_ERROR} to the session end for a fatal error; does nothing otherwise. */
  public void escalate(SessionEnd session) {
    escalation.accept(session);
  }

  /** The one error escalation both containing sites use: classify, then escalate. */
  public static Consumer<Throwable> escalationTo(SessionEnd session) {
    return thrown -> of(thrown).escalate(session);
  }
}
