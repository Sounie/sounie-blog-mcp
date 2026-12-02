package nz.sounie.blogmcp.catalog.application;

/**
 * Port: tells a sync whether a stop has been requested. Consulted only at unit boundaries (before
 * each page and each entry), so the unit in flight always finishes (app.md 3.10, ADR 0012).
 */
@FunctionalInterface
public interface SyncStop {

  /** Never asks for a stop. */
  SyncStop NEVER = () -> false;

  boolean stopRequested();
}
