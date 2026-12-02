package nz.sounie.blogmcp.app;

import java.util.function.Consumer;

/**
 * Whether a caught error is fatal (app.md 3.11, ADR 0013): a {@link VirtualMachineError} is {@link
 * #FATAL}; anything else is {@link #CONTAINED}. Only the thrown type counts, not its causes.
 */
public enum ErrorSeverity {
  /** The JVM is broken or out of resources: the session ends with {@code FATAL_ERROR}. */
  FATAL,
  /** Logged by the containing code; nothing more happens. */
  CONTAINED;

  /** The severity of the thrown object, by its own type only. */
  public static ErrorSeverity of(Throwable thrown) {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** Reports {@code FATAL_ERROR} to the session end for a fatal error; does nothing otherwise. */
  public void escalate(SessionEnd session) {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** The one error escalation both containing sites use: classify, then escalate. */
  public static Consumer<Throwable> escalationTo(SessionEnd session) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
