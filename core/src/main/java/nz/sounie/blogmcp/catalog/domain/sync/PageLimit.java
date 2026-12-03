package nz.sounie.blogmcp.catalog.domain.sync;

/**
 * The most pages one sync reads from one site (catalog.md 3.7). A source that still has a next page
 * after the limit ends the sync {@code PARTIAL}, never {@code COMPLETED}.
 */
public record PageLimit(int pages) {

  /** At most 50 pages per site per sync. */
  public static final PageLimit PER_SYNC = new PageLimit(50);

  public PageLimit {
    if (pages < 1) {
      throw new IllegalArgumentException("A page limit must allow at least one page: " + pages);
    }
  }

  /**
   * @param pagesFetched how many pages this sync has fetched so far
   * @throws PageLimitReached when {@code pagesFetched} has reached the limit
   */
  public void beforeFetch(int pagesFetched) {
    if (pagesFetched >= pages) {
      throw new PageLimitReached(
          "stopped at the page limit of " + pages + " pages; the listing may continue");
    }
  }
}
