package nz.sounie.blogmcp.catalog.adapter.out;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.util.Optional;

/**
 * What one sync request answered: the status, the headers and the body, which is empty when it
 * passed the size limit and was cut off (catalog.md 3.7). The body is still in its content coding
 * (catalog.md 3.10) until a 200 response decodes it.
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

  /** The coding the body was sent in, from the headers (catalog.md 3.10). */
  ContentCoding coding() {
    return ContentCoding.of(headers);
  }

  /**
   * The outcome of reading a 200 body: decoded by its coding, or too large when it was cut off as
   * received.
   */
  AttemptOutcome decodedBody() {
    return body.map(bytes -> coding().decode(bytes, this))
        .orElseGet(() -> new AttemptOutcome.Permanent(tooLarge()));
  }

  /** A decoded body: used as UTF-8 text when within the size limit, otherwise too large. */
  AttemptOutcome withinLimit(byte[] decoded) {
    return decoded.length > maxBodyBytes
        ? new AttemptOutcome.Permanent(tooLarge())
        : new ContentCoding.Identity().decode(decoded, this);
  }

  String httpStatus() {
    return "HTTP " + statusCode + " from " + uri;
  }

  String tooLarge() {
    return "Response from " + uri + " is larger than " + maxBodyBytes + " bytes";
  }
}
