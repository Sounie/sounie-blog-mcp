package nz.sounie.blogmcp.catalog.application;

/** How a sync ended. */
public enum SyncOutcome {
  /** Every page was handled. */
  COMPLETED(false),
  /** Failed after at least one page was handled. */
  PARTIAL(true),
  /** No page was handled. */
  FAILED(true),
  /** A sync for the same site was already running. */
  SKIPPED(false),
  /**
   * A stop signal ended the sync at a unit boundary before every page was handled; the {@code
   * PARTIAL} rules apply.
   */
  STOPPED(false);

  private final boolean failed;

  SyncOutcome(boolean failed) {
    this.failed = failed;
  }

  /** Whether the sync failed, wholly ({@code FAILED}) or part-way ({@code PARTIAL}). */
  boolean failed() {
    return failed;
  }
}
