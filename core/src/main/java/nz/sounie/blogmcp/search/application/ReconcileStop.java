package nz.sounie.blogmcp.search.application;

/**
 * Port: tells a reconcile whether a stop has been requested. Consulted only between decisions, so
 * the decision in flight always finishes (app.md 3.10, ADR 0012).
 */
@FunctionalInterface
public interface ReconcileStop {

  /** Never asks for a stop. */
  ReconcileStop NEVER = () -> false;

  boolean stopRequested();
}
