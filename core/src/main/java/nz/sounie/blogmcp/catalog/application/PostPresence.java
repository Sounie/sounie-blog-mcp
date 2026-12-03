package nz.sounie.blogmcp.catalog.application;

/**
 * The source's answer to a withdrawal confirmation (catalog.md 3.9, ADR 0016). Each answer decides
 * whether the unlisted post is withdrawn and whether the confirmation pass goes on.
 */
public enum PostPresence {
  /** HTTP 401, 403, 404 or 410: the public can't read the post, so it is withdrawn. */
  GONE {
    @Override
    void settle(Runnable withdraw) {
      withdraw.run();
    }
  },
  /** HTTP 200: the post is still there, so it is kept. */
  PRESENT,
  /** Any other permanent answer: the post is kept. */
  UNCONFIRMED,
  /** Retries exhausted, or a stop prevented an attempt: the post is kept and the pass ends. */
  UNREACHABLE {
    @Override
    boolean endsPass() {
      return true;
    }
  };

  /** Runs {@code withdraw} only when the post is confirmed gone. */
  void settle(Runnable withdraw) {
    // Every answer other than GONE keeps the post.
  }

  /** Whether this answer ends the confirmation pass. */
  boolean endsPass() {
    return false;
  }
}
