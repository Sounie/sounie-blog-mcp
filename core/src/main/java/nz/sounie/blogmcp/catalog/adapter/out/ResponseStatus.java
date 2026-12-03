package nz.sounie.blogmcp.catalog.adapter.out;

/** What a sync response's status means for the attempt (catalog.md 3.7). */
enum ResponseStatus {
  /** 200: read the body. */
  OK {
    @Override
    AttemptOutcome outcome(ReceivedResponse response) {
      return response
          .text()
          .<AttemptOutcome>map(text -> new AttemptOutcome.Succeeded(text, response.headers()))
          .orElseGet(() -> new AttemptOutcome.Permanent(response.tooLarge()));
    }
  },
  /** 401, 403, 404 and 410: the post is gone for a confirmation; permanent for a listing. */
  GONE {
    @Override
    AttemptOutcome outcome(ReceivedResponse response) {
      throw new UnsupportedOperationException("not implemented yet");
    }
  },
  /** 5xx: worth retrying. */
  TRANSIENT {
    @Override
    AttemptOutcome outcome(ReceivedResponse response) {
      return new AttemptOutcome.Transient(response.httpStatus());
    }
  },
  /** Any other status, including 408 and 429: never retried. */
  PERMANENT {
    @Override
    AttemptOutcome outcome(ReceivedResponse response) {
      return new AttemptOutcome.Permanent(response.httpStatus());
    }
  };

  private static final int OK_STATUS = 200;
  private static final int SERVER_ERRORS = 500;

  static ResponseStatus of(int statusCode) {
    if (statusCode == OK_STATUS) {
      return OK;
    }
    return statusCode >= SERVER_ERRORS ? TRANSIENT : PERMANENT;
  }

  /** The attempt's outcome for a response with this status. */
  abstract AttemptOutcome outcome(ReceivedResponse response);
}
