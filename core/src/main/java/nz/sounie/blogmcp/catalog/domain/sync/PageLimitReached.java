package nz.sounie.blogmcp.catalog.domain.sync;

/** A sync reached the page limit while the listing still had a next page (catalog.md 3.7). */
public final class PageLimitReached extends SourceUnavailable {

  private static final long serialVersionUID = 1L;

  public PageLimitReached(String message) {
    super(message);
  }
}
