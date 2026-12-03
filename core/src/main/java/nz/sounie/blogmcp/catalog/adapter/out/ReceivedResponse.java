package nz.sounie.blogmcp.catalog.adapter.out;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * What one sync request answered: the status, the headers and the body, which is empty when it
 * passed the size limit and was cut off (catalog.md 3.7).
 */
record ReceivedResponse(
    URI uri, int statusCode, HttpHeaders headers, Optional<byte[]> body, int maxBodyBytes) {

  /** A response the client delivered (its body may still have been cut to empty). */
  static ReceivedResponse of(HttpResponse<Optional<byte[]>> response, URI uri, int maxBodyBytes) {
    return new ReceivedResponse(
        uri, response.statusCode(), response.headers(), response.body(), maxBodyBytes);
  }

  /**
   * A response whose body was cut off, from its status and headers alone: the client may fail the
   * exchange once the body is cancelled, but the outcome no longer depends on the body.
   */
  static ReceivedResponse cut(HttpResponse.ResponseInfo info, URI uri, int maxBodyBytes) {
    return new ReceivedResponse(
        uri, info.statusCode(), info.headers(), Optional.empty(), maxBodyBytes);
  }

  /** What this response means for the attempt. */
  AttemptOutcome outcome() {
    return ResponseStatus.of(statusCode).outcome(this);
  }

  /** The body as UTF-8 text (JSON), or empty when it was cut off. */
  Optional<String> text() {
    return body.map(bytes -> new String(bytes, StandardCharsets.UTF_8));
  }

  String httpStatus() {
    return "HTTP " + statusCode + " from " + uri;
  }

  String tooLarge() {
    return "Response from " + uri + " is larger than " + maxBodyBytes + " bytes";
  }
}
