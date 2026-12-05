package nz.sounie.blogmcp.catalog.adapter.out;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import nz.sounie.blogmcp.catalog.application.PostPresence;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.catalog.domain.post.SourcePostId;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * GETs JSON from a blog platform (catalog.md 3.7). Each request attempt is bounded in time (the
 * whole response, body included) and size; a transient failure is retried under the retry policy,
 * and no attempt or pause starts once the sync stop is requested. On a listing request ({@link
 * #get}) every failure that is final becomes {@link SourceUnavailable}; a withdrawal confirmation
 * ({@link #presence}) reads it as a {@link PostPresence} instead (catalog.md 3.9).
 */
final class JsonHttp {

  /** The {@code gzip} token is what Google asks for before serving gzip (catalog.md 3.10). */
  static final String USER_AGENT =
      "blog-mcp/0.1 (+https://github.com/Sounie/sounie-blog-mcp) (gzip)";

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

  /** A parsed JSON response with its headers. */
  record Response(JsonNode body, HttpHeaders headers) {}

  private final HttpClient httpClient;
  private final HttpLimits limits;
  private final RetryPolicy retry;
  private final Pause pause;
  private final ObjectMapper json = JsonMapper.builder().build();

  /** The production limits, retry policy and pause. */
  JsonHttp(HttpClient httpClient) {
    this(httpClient, HttpLimits.SYNC, RetryPolicy.SYNC, Pause.SLEEP);
  }

  /** Tests pass short limits and a recording pause (catalog.md 3.7). */
  JsonHttp(HttpClient httpClient, HttpLimits limits, RetryPolicy retry, Pause pause) {
    this.httpClient = httpClient;
    this.limits = limits;
    this.retry = retry;
    this.pause = pause;
  }

  /** An HTTP client with a 5 s connect timeout that follows normal redirects. */
  static HttpClient defaultClient() {
    return HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
  }

  /**
   * @param base the API base, e.g. the site's base URL
   * @param path path below the base, starting with {@code /}
   * @param query query parameters in order; values are URL-encoded
   * @param stop the sync's stop, consulted before every attempt and every pause
   * @throws SourceUnavailable once retrying is over or stopped, or when the JSON is unreadable
   */
  Response get(URI base, String path, Map<String, String> query, SyncStop stop) {
    HttpRequest request = request(base, path, query);
    AttemptOutcome.Succeeded response = retry.run(() -> attempt(request), pause, stop).body();
    return new Response(parse(response.text(), request.uri()), response.headers());
  }

  /**
   * A withdrawal confirmation (catalog.md 3.9): the same request, limits, retry policy and stop as
   * {@link #get}, read as a {@link PostPresence}. The body is not parsed, and nothing is thrown for
   * an HTTP or transport failure.
   */
  PostPresence presence(URI base, String path, Map<String, String> query, SyncStop stop) {
    HttpRequest request = request(base, path, query);
    return retry.run(() -> attempt(request), pause, stop).presence();
  }

  private HttpRequest request(URI base, String path, Map<String, String> query) {
    URI uri = URI.create(withoutTrailingSlash(base.toString()) + path + "?" + encode(query));
    return HttpRequest.newBuilder(uri)
        .GET()
        .timeout(limits.attemptTimeout())
        .header("Accept", "application/json")
        .header("Accept-Encoding", "gzip")
        .header("User-Agent", USER_AGENT)
        .build();
  }

  /**
   * One attempt: the whole response within the attempt timeout, its body within the size limit. On
   * expiry the exchange is cancelled. A cut body cancels the exchange, and the client may then fail
   * it instead of delivering the empty body, so a failure after a cut is answered from the cut
   * response's status and headers.
   */
  private AttemptOutcome attempt(HttpRequest request) {
    URI uri = request.uri();
    AtomicReference<HttpResponse.ResponseInfo> cut = new AtomicReference<>();
    CompletableFuture<HttpResponse<Optional<byte[]>>> pending =
        httpClient.sendAsync(
            request, info -> new CappedBody(limits.maxBodyBytes(), () -> cut.set(info)));
    try {
      return ReceivedResponse.of(
              pending.get(limits.attemptTimeout().toMillis(), TimeUnit.MILLISECONDS),
              uri,
              limits.maxBodyBytes())
          .outcome();
    } catch (TimeoutException e) {
      pending.cancel(true);
      return new AttemptOutcome.Transient(timedOut(uri));
    } catch (ExecutionException e) {
      return Optional.ofNullable(cut.get())
          .map(info -> ReceivedResponse.cut(info, uri, limits.maxBodyBytes()).outcome())
          .orElseGet(() -> new AttemptOutcome.Transient(failure(uri, e.getCause())));
    } catch (InterruptedException e) {
      // The job is never interrupted (ADR 0012); if it is, don't retry.
      Thread.currentThread().interrupt();
      pending.cancel(true);
      return new AttemptOutcome.Permanent("Interrupted while reading " + uri);
    }
  }

  /** A transport failure; the request's own timeout reads like the attempt timeout. */
  private String failure(URI uri, Throwable cause) {
    return switch (cause) {
      case HttpTimeoutException timeout -> timedOut(uri);
      default -> "Could not reach " + uri + ": " + cause;
    };
  }

  private String timedOut(URI uri) {
    return "No complete response from "
        + uri
        + " within "
        + limits.attemptTimeout().toMillis()
        + " ms (timed out)";
  }

  private JsonNode parse(String text, URI uri) {
    try {
      return json.readTree(text);
    } catch (JacksonException e) {
      throw new SourceUnavailable("Unreadable JSON from " + uri, e);
    }
  }

  /**
   * A source post ID as one URL path segment: encoded, so that an ID can never reach another
   * resource. The platforms' IDs are digits, which are unchanged.
   */
  static String pathSegment(SourcePostId id) {
    return URLEncoder.encode(id.value(), StandardCharsets.UTF_8);
  }

  private static String withoutTrailingSlash(String base) {
    return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
  }

  private static String encode(Map<String, String> query) {
    return query.entrySet().stream()
        .map(
            parameter ->
                URLEncoder.encode(parameter.getKey(), StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(parameter.getValue(), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
  }
}
