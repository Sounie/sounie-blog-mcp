package nz.sounie.blogmcp.catalog.adapter.out;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * How a sync response's body is compressed, as its {@code Content-Encoding} header says (catalog.md
 * 3.10). Chosen once per response; each variant turns a 200 body into the attempt's outcome, and
 * none of them throws.
 */
sealed interface ContentCoding {

  /**
   * The coding a response used: absent, blank or {@code identity} is {@link Identity}; {@code gzip}
   * or {@code x-gzip} (trimmed, ignoring case) is {@link Gzip}; anything else, a list of codings
   * included, is {@link Unsupported}.
   */
  static ContentCoding of(HttpHeaders headers) {
    String value = String.join(", ", headers.allValues("Content-Encoding"));
    return Optional.ofNullable(KnownCodings.BY_TOKEN.get(value.strip().toLowerCase(Locale.ROOT)))
        .orElseGet(() -> new Unsupported(value));
  }

  /** The attempt's outcome for a 200 response whose body arrived as {@code received}. */
  AttemptOutcome decode(byte[] received, ReceivedResponse response);

  /** No compression: the body is used as received, read as UTF-8. */
  record Identity() implements ContentCoding {

    @Override
    public AttemptOutcome decode(byte[] received, ReceivedResponse response) {
      return new AttemptOutcome.Succeeded(
          new String(received, StandardCharsets.UTF_8), response.headers());
    }
  }

  /**
   * Gzip: inflated, reading at most one byte past the size limit, so a body that would inflate
   * further is too large without being inflated in full.
   */
  record Gzip() implements ContentCoding {

    @Override
    public AttemptOutcome decode(byte[] received, ReceivedResponse response) {
      try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(received))) {
        return response.withinLimit(gzip.readNBytes(response.maxBodyBytes() + 1));
      } catch (IOException e) {
        return new AttemptOutcome.Permanent("Corrupt gzip body from " + response.uri() + ": " + e);
      }
    }
  }

  /** Any coding we didn't offer: the body can't be read, and asking again won't change that. */
  record Unsupported(String coding) implements ContentCoding {

    @Override
    public AttemptOutcome decode(byte[] received, ReceivedResponse response) {
      return new AttemptOutcome.Permanent(
          "Unsupported Content-Encoding '" + coding + "' from " + response.uri());
    }
  }

  /** The tokens we recognise, normalised (trimmed, lower case). */
  final class KnownCodings {

    private static final Map<String, ContentCoding> BY_TOKEN =
        Map.of(
            "", new Identity(),
            "identity", new Identity(),
            "gzip", new Gzip(),
            "x-gzip", new Gzip());

    private KnownCodings() {}
  }
}
