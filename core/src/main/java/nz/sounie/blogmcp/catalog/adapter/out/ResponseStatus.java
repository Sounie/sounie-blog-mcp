package nz.sounie.blogmcp.catalog.adapter.out;

/** What a sync response's status means for the attempt (catalog.md 3.7). */
enum ResponseStatus {
  /** 200: read the body. */
  OK,
  /** 5xx: worth retrying. */
  TRANSIENT,
  /** Any other status, including 408 and 429: never retried. */
  PERMANENT;

  static ResponseStatus of(int statusCode) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
