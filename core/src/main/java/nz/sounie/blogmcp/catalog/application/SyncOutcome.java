package nz.sounie.blogmcp.catalog.application;

/** How a sync ended. */
public enum SyncOutcome {
  /** Every page was handled. */
  COMPLETED,
  /** Failed after at least one page was handled. */
  PARTIAL,
  /** No page was handled. */
  FAILED,
  /** A sync for the same site was already running. */
  SKIPPED,
  /**
   * A stop signal ended the sync at a unit boundary before every page was handled; the {@code
   * PARTIAL} rules apply.
   */
  STOPPED
}
