package nz.sounie.blogmcp.catalog.adapter.out;

import java.net.http.HttpHeaders;
import java.util.function.Supplier;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;

/** What one request attempt gave (catalog.md 3.7). The variant decides whether to try again. */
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

  /** Why the attempt ended as it did; a stopped retry reports the last failure's reason. */
  String reason();

  /** A 200 response, read in full within the limits. */
  record Succeeded(String text, HttpHeaders headers) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      return this;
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
  }

  /** Any other status, or a body over the size limit: never tried again. */
  record Permanent(String reason) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      throw new SourceUnavailable(reason);
    }
  }

  /** A transient failure that the sync stop kept from being tried again. */
  record Stopped(String reason) implements AttemptOutcome {

    @Override
    public Succeeded body() {
      throw new SourceUnavailable(reason + " (not retried: stop requested)");
    }
  }
}
