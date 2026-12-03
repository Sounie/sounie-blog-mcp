package nz.sounie.blogmcp.catalog.domain.sync;

/**
 * A blog source could not be read (transport failure or HTTP error), or (phase 3) a sync reached
 * the page limit ({@link PageLimitReached}).
 */
public class SourceUnavailable extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public SourceUnavailable(String message) {
    super(message);
  }

  public SourceUnavailable(String message, Throwable cause) {
    super(message, cause);
  }
}
