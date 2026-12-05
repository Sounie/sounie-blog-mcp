package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Which coding a sync response used, and how each coding turns a 200 body into the attempt's
 * outcome (catalog.md 3.10). Every coding rule is tested here, once; {@code JsonHttpTest} checks
 * the wiring against real HTTP.
 */
class ContentCodingTest {

  private static final URI URI_OF_PAGE = URI.create("https://blog2.sounie.nz/wp-json/wp/v2/posts");
  private static final int SIZE_LIMIT = 1024;
  private static final String LISTING = "[{\"id\":1},{\"id\":2}]";

  private static HttpHeaders noHeaders() {
    return HttpHeaders.of(Map.of(), (name, value) -> true);
  }

  private static HttpHeaders contentEncoding(String value) {
    return HttpHeaders.of(Map.of("Content-Encoding", List.of(value)), (name, values) -> true);
  }

  private static ReceivedResponse ok(HttpHeaders headers, byte[] body) {
    return new ReceivedResponse(URI_OF_PAGE, 200, headers, Optional.of(body), SIZE_LIMIT);
  }

  /** Decodes {@code received} by the coding its {@code Content-Encoding} header names. */
  private static AttemptOutcome decode(String contentEncoding, byte[] received) {
    HttpHeaders headers = contentEncoding(contentEncoding);
    return ContentCoding.of(headers).decode(received, ok(headers, received));
  }

  /** A JSON array of exactly {@code bytes} ASCII bytes. */
  private static String jsonOfLength(int bytes) {
    return "[\"" + "a".repeat(bytes - 4) + "\"]";
  }

  @Nested
  class WhichCoding {

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"gzip", "GZIP", " gzip ", "x-gzip"})
    @DisplayName("AC-CAT-61: gzip and x-gzip, ignoring case and surrounding spaces, are Gzip")
    void gzip_tokens_are_gzip(String value) {
      assertThat(ContentCoding.of(contentEncoding(value))).isInstanceOf(ContentCoding.Gzip.class);
    }

    @Test
    @DisplayName("AC-CAT-62: no Content-Encoding header is Identity")
    void no_header_is_identity() {
      assertThat(ContentCoding.of(noHeaders())).isInstanceOf(ContentCoding.Identity.class);
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"", "  ", "identity"})
    @DisplayName("AC-CAT-62: a blank header and identity are Identity")
    void blank_and_identity_are_identity(String value) {
      assertThat(ContentCoding.of(contentEncoding(value)))
          .isInstanceOf(ContentCoding.Identity.class);
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"br", "deflate", "compress", "gzip, br"})
    @DisplayName(
        "AC-CAT-63: any other coding, a list of codings included, is Unsupported with its value")
    void other_codings_are_unsupported(String value) {
      assertThat(ContentCoding.of(contentEncoding(value)))
          .isEqualTo(new ContentCoding.Unsupported(value));
    }
  }

  @Nested
  class IdentityDecoding {

    @Test
    @DisplayName("AC-CAT-62: an identity body succeeds as received, read as UTF-8")
    void an_identity_body_is_used_as_received() {
      byte[] received = "[\"Kia ora – café\"]".getBytes(StandardCharsets.UTF_8);
      HttpHeaders headers = noHeaders();

      AttemptOutcome outcome = ContentCoding.of(headers).decode(received, ok(headers, received));

      assertThat(outcome).isEqualTo(new AttemptOutcome.Succeeded("[\"Kia ora – café\"]", headers));
    }
  }

  @Nested
  class GzipDecoding {

    @Test
    @DisplayName("AC-CAT-61: a gzip body succeeds with the inflated text and the headers")
    void a_gzip_body_is_inflated() {
      byte[] received = GzipBytes.of(LISTING);
      HttpHeaders headers = contentEncoding("gzip");

      AttemptOutcome outcome = ContentCoding.of(headers).decode(received, ok(headers, received));

      assertThat(outcome).isEqualTo(new AttemptOutcome.Succeeded(LISTING, headers));
    }

    @Test
    @DisplayName("AC-CAT-64: a body that inflates to exactly the size limit is kept")
    void a_body_inflating_to_exactly_the_limit_is_kept() {
      String document = jsonOfLength(SIZE_LIMIT);

      AttemptOutcome outcome = decode("gzip", GzipBytes.of(document));

      assertThat(outcome)
          .isInstanceOfSatisfying(
              AttemptOutcome.Succeeded.class,
              succeeded -> assertThat(succeeded.text()).isEqualTo(document));
    }

    @Test
    @DisplayName("AC-CAT-64: a body that inflates one byte past the size limit is too large")
    void a_body_inflating_one_byte_past_the_limit_is_too_large() {
      byte[] received = GzipBytes.of(jsonOfLength(SIZE_LIMIT + 1));

      AttemptOutcome outcome = decode("gzip", received);

      assertThat(outcome)
          .isEqualTo(
              new AttemptOutcome.Permanent(ok(contentEncoding("gzip"), received).tooLarge()));
    }

    /**
     * A gzip bomb: 4 GiB of JSON whitespace in about 4 MB. Inflating it in full can't succeed (no
     * byte array holds 4 GiB), so a too-large outcome shows the read stopped near the limit.
     */
    @Test
    @DisplayName("AC-CAT-64: gigabytes of whitespace are too large without being inflated in full")
    void a_gzip_bomb_is_too_large_without_being_inflated_in_full() {
      String mebibyteOfSpaces = " ".repeat(1024 * 1024);
      byte[] received = GzipBytes.repeated(mebibyteOfSpaces, 4096);

      AttemptOutcome outcome = decode("gzip", received);

      assertThat(outcome)
          .isInstanceOfSatisfying(
              AttemptOutcome.Permanent.class,
              permanent -> assertThat(permanent.reason()).contains("larger than 1024 bytes"));
    }

    static Stream<Arguments> corruptBodies() {
      return Stream.of(
          Arguments.of("plain JSON bytes", LISTING.getBytes(StandardCharsets.UTF_8)),
          Arguments.of("truncated before its trailer", GzipBytes.truncated(LISTING)),
          Arguments.of("empty", new byte[0]));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corruptBodies")
    @DisplayName("AC-CAT-65: a body that isn't valid gzip is a permanent failure naming the URI")
    void a_corrupt_gzip_body_is_permanent(String description, byte[] received) {
      AttemptOutcome outcome = decode("gzip", received);

      assertThat(outcome)
          .isInstanceOfSatisfying(
              AttemptOutcome.Permanent.class,
              permanent ->
                  assertThat(permanent.reason())
                      .startsWith("Corrupt gzip body from " + URI_OF_PAGE));
    }
  }

  @Nested
  class UnsupportedDecoding {

    @Test
    @DisplayName("AC-CAT-63: an unsupported coding is a permanent failure naming it and the URI")
    void an_unsupported_coding_is_permanent() {
      AttemptOutcome outcome = decode("br", LISTING.getBytes(StandardCharsets.UTF_8));

      assertThat(outcome)
          .isEqualTo(
              new AttemptOutcome.Permanent(
                  "Unsupported Content-Encoding 'br' from " + URI_OF_PAGE));
    }
  }
}
