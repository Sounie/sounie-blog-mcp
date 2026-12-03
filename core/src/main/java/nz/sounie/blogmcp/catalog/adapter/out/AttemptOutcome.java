package nz.sounie.blogmcp.catalog.adapter.out;

import java.net.http.HttpHeaders;
import java.util.function.Supplier;
import nz.sounie.blogmcp.catalog.application.PostPresence;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;

/**
 * What one request attempt gave (catalog.md 3.7). The variant decides whether to try again, and
 * answers both readings: {@link #body()} for a listing and {@link #presence()} for a withdrawal
 * confirmation (catalog.md 3.9).
 */
sealed interface AttemptOutcome {

  /** {@link Transient} calls {@code retry}; every other outcome is final and returns itself. */
  default AttemptOutcome orElseRetry(Supplier<AttemptOutcome> retry) {
    return this;
  }

  /**
   * The successful response, or {@link SourceUnavailable} naming why there is none.
   *
   * @throws SourceUnavailable for every outcome other than {@link Succeeded}
   */
  Succeeded body();

  /**
   * The answer to a withdrawal confirmation (catalog.md 3.9): {@code PRESENT} for a success, {@code
   * GONE} for {@link Gone}, {@code UNCONFIRMED} for a permanent failure, {@code UNREACHABLE} for
   * exhausted retries or a stop.
   */
  PostPresence presence();

  /** Why the attempt ended as it did; a stopped retry reports the last failure's reason. */
  String reason();

  /** A 200 response, read in full within the limits. */
  record Succeeded(String text, HttpHeaders headers) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      return this;
    }

    @Override
    public PostPresence presence() {
      throw new UnsupportedOperationException("not implemented yet");
    }

    @Override
    public String reason() {
      return "succeeded";
    }
  }

  /** A transport failure (timeout included) or a 5xx: worth trying again. */
  record Transient(String reason) implements AttemptOutcome {

    @Override
    public AttemptOutcome orElseRetry(Supplier<AttemptOutcome> retry) {
      return retry.get();
    }

    /** Reached only once every attempt of the production policy has failed. */
    @Override
    public Succeeded body() {
      throw new SourceUnavailable(reason + " (after " + RetryPolicy.SYNC.attempts() + " attempts)");
    }

    @Override
    public PostPresence presence() {
      throw new UnsupportedOperationException("not implemented yet");
    }
  }

  /** Any other status, or a body over the size limit: never tried again. */
  record Permanent(String reason) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      throw new SourceUnavailable(reason);
    }

    @Override
    public PostPresence presence() {
      throw new UnsupportedOperationException("not implemented yet");
    }
  }

  /**
   * HTTP 401, 403, 404 or 410 (catalog.md 3.9): never tried again. A listing treats it exactly as
   * {@link Permanent}; a withdrawal confirmation reads it as gone.
   */
  record Gone(String reason) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      throw new UnsupportedOperationException("not implemented yet");
    }

    @Override
    public PostPresence presence() {
      throw new UnsupportedOperationException("not implemented yet");
    }
  }

  /** A transient failure that the sync stop kept from being tried again. */
  record Stopped(String reason) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      throw new SourceUnavailable(reason + " (not retried: stop requested)");
    }

    @Override
    public PostPresence presence() {
      throw new UnsupportedOperationException("not implemented yet");
    }
  }
}
