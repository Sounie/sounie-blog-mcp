package nz.sounie.blogmcp.catalog.adapter.out;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import nz.sounie.blogmcp.catalog.application.PostPresence;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Bounded, retried, stop-aware requests (catalog.md 3.7) against real HTTP. Short limits keep the
 * tests fast: an attempt timeout of 500 ms and a size limit of 1,024 bytes; pauses are recorded.
 */
class JsonHttpTest {

  private static final String PATH = "/listing";
  private static final Duration ATTEMPT_TIMEOUT = Duration.ofMillis(500);
  private static final int SIZE_LIMIT = 1024;
  private static final String LISTING = "[{\"id\":1},{\"id\":2}]";

  @RegisterExtension
  static final WireMockExtension api =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  private final RecordingPause pause = new RecordingPause();

  private JsonHttp http(HttpLimits limits) {
    return new JsonHttp(JsonHttp.defaultClient(), limits, RetryPolicy.SYNC, pause);
  }

  private JsonHttp.Response fetch(SyncStop stop) {
    return http(new HttpLimits(ATTEMPT_TIMEOUT, SIZE_LIMIT))
        .get(URI.create(api.baseUrl()), PATH, Map.of(), stop);
  }

  private JsonHttp.Response fetch() {
    return fetch(SyncStop.NEVER);
  }

  private static void serve(ResponseDefinitionBuilder response) {
    api.stubFor(get(urlPathEqualTo(PATH)).willReturn(response));
  }

  /** Serves the responses in turn, the last one for every later request. */
  private static void serveInTurn(ResponseDefinitionBuilder... responses) {
    for (int i = 0; i < responses.length; i++) {
      String state = i == 0 ? Scenario.STARTED : "response " + i;
      var stub =
          get(urlPathEqualTo(PATH))
              .inScenario("in turn")
              .whenScenarioStateIs(state)
              .willReturn(responses[i]);
      api.stubFor(i + 1 < responses.length ? stub.willSetStateTo("response " + (i + 1)) : stub);
    }
  }

  private static int requests() {
    return api.findAll(getRequestedFor(urlPathEqualTo(PATH))).size();
  }

  /** A JSON array of exactly {@code bytes} ASCII bytes. */
  private static String jsonOfLength(int bytes) {
    return "[\"" + "a".repeat(bytes - 4) + "\"]";
  }

  private static Duration since(long startNanos) {
    return Duration.ofNanos(System.nanoTime() - startNanos);
  }

  @Nested
  class AttemptTimeout {

    @Test
    @DisplayName(
        "AC-CAT-43: prompt headers with a body dribbling past the attempt timeout is a transient"
            + " failure on every attempt")
    void a_body_dribbling_past_the_timeout_fails_each_attempt_at_the_timeout() {
      serve(okJson(LISTING).withChunkedDribbleDelay(10, 3_000));
      long start = System.nanoTime();

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContainingAll("timed out", "after 3 attempts");

      assertThat(since(start))
          .as("well under the 9 s three dribbles take")
          .isLessThan(ofSeconds(4));
      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @Test
    @DisplayName("AC-CAT-43: headers delayed past the attempt timeout is a transient failure")
    void headers_delayed_past_the_timeout_fail_each_attempt_at_the_timeout() {
      serve(okJson(LISTING).withFixedDelay(3_000));
      long start = System.nanoTime();

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContainingAll("timed out", "after 3 attempts");

      assertThat(since(start)).isLessThan(ofSeconds(4));
      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @Test
    @DisplayName("AC-CAT-43: a response within the timeout is returned after one request")
    void a_prompt_response_is_returned_after_one_request() {
      serve(okJson(LISTING));

      JsonHttp.Response response = fetch();

      assertThat(response.body().size()).isEqualTo(2);
      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }
  }

  @Nested
  class TransientFailures {

    @Test
    @DisplayName("AC-CAT-44: 503, then a reset connection, then 200: the 200 is used")
    void retries_a_server_error_and_a_reset_connection_and_uses_the_success() {
      serveInTurn(
          aResponse().withStatus(503).withBody("busy"),
          aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER),
          okJson(LISTING));

      JsonHttp.Response response = fetch();

      assertThat(response.body().size()).isEqualTo(2);
      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @ParameterizedTest(name = "HTTP {0}, then 200")
    @ValueSource(ints = {500, 502, 504})
    @DisplayName("AC-CAT-44: a 5xx followed by a 200 gives the 200 after one 1 s pause")
    void retries_a_server_error_once(int status) {
      serveInTurn(aResponse().withStatus(status), okJson(LISTING));

      JsonHttp.Response response = fetch();

      assertThat(response.body().size()).isEqualTo(2);
      assertThat(requests()).isEqualTo(2);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1));
    }

    @Test
    @DisplayName("AC-CAT-45: 503 every time: 3 requests, pauses 1 s and 2 s, then unavailable")
    void exhausted_retries_make_the_source_unavailable() {
      serve(aResponse().withStatus(503).withBody("busy"));

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContainingAll("HTTP 503", "after 3 attempts");

      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }
  }

  @Nested
  class PermanentFailures {

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {400, 401, 403, 404, 408, 410, 429})
    @DisplayName(
        "AC-CAT-46 / AC-CAT-58: a permanent or gone status on a listing request is not retried,"
            + " 408 and 429 included")
    void a_permanent_status_is_not_retried(int status) {
      serveInTurn(aResponse().withStatus(status), okJson(LISTING));

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("HTTP " + status)
          .message()
          .doesNotContain("after 3 attempts");

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-46: a 200 whose body is not JSON is unavailable after one request")
    void unreadable_json_is_not_retried() {
      serveInTurn(okJson("<html>not json"), okJson(LISTING));

      assertThatThrownBy(JsonHttpTest.this::fetch).isInstanceOf(SourceUnavailable.class);

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }
  }

  @Nested
  class SizeLimit {

    @Test
    @DisplayName("AC-CAT-47: a declared body one byte over the limit is cut off and not retried")
    void a_declared_body_over_the_limit_is_not_retried() {
      String body = jsonOfLength(SIZE_LIMIT + 1);
      serveInTurn(
          okJson(body).withHeader("Content-Length", String.valueOf(SIZE_LIMIT + 1)),
          okJson(LISTING));

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("larger than");

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-47: a chunked body one byte over the limit is cut off and not retried")
    void a_chunked_body_over_the_limit_is_not_retried() {
      String body = jsonOfLength(SIZE_LIMIT + 1);
      serveInTurn(okJson(body).withChunkedDribbleDelay(5, 50), okJson(LISTING));

      assertThatThrownBy(JsonHttpTest.this::fetch)
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("larger than");

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-47: a body of exactly the limit is returned")
    void a_body_of_exactly_the_limit_is_returned() {
      serve(okJson(jsonOfLength(SIZE_LIMIT)));

      JsonHttp.Response response = fetch();

      assertThat(response.body().get(0).stringValue()).hasSize(SIZE_LIMIT - 4);
    }

    @Test
    @DisplayName("AC-CAT-47: a body of several megabytes is cut off before it has finished sending")
    void a_large_body_is_cut_off_without_being_read_in_full() {
      serve(okJson(jsonOfLength(4 * 1024 * 1024)).withChunkedDribbleDelay(64, 3_000));
      JsonHttp http = http(new HttpLimits(ofSeconds(5), SIZE_LIMIT));
      long start = System.nanoTime();

      assertThatThrownBy(() -> http.get(URI.create(api.baseUrl()), PATH, Map.of(), SyncStop.NEVER))
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContaining("larger than");

      assertThat(since(start)).as("before the 3 s dribble ends").isLessThan(ofSeconds(2));
      assertThat(requests()).isEqualTo(1);
    }
  }

  @Nested
  class Stop {

    @Test
    @DisplayName(
        "AC-CAT-50: a stop requested after the first request: no pause, no retry, unavailable")
    void a_stop_after_the_first_request_prevents_the_retry() {
      serve(aResponse().withStatus(503).withFixedDelay(100));
      SyncStop stopAfterFirstRequest = () -> requests() >= 1;

      assertThatThrownBy(() -> fetch(stopAfterFirstRequest))
          .isInstanceOf(SourceUnavailable.class)
          .hasMessageContainingAll("HTTP 503", "(not retried: stop requested)");

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEqualTo(List.of());
    }
  }

  /** Withdrawal confirmations (catalog.md 3.9): the answer, never an exception. */
  @Nested
  class Presence {

    private PostPresence presence(SyncStop stop) {
      return http(new HttpLimits(ATTEMPT_TIMEOUT, SIZE_LIMIT))
          .presence(URI.create(api.baseUrl()), PATH, Map.of(), stop);
    }

    private PostPresence presence() {
      return presence(SyncStop.NEVER);
    }

    @Test
    @DisplayName("AC-CAT-58: a 200 is PRESENT after one request")
    void a_success_is_present() {
      serve(okJson("{\"id\":123}"));

      assertThat(presence()).isEqualTo(PostPresence.PRESENT);

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {401, 403, 404, 410})
    @DisplayName("AC-CAT-58: 401, 403, 404 and 410 are GONE after one request, with no pause")
    void a_gone_status_is_gone_without_a_retry(int status) {
      serveInTurn(aResponse().withStatus(status), okJson("{\"id\":123}"));

      assertThat(presence()).isEqualTo(PostPresence.GONE);

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-58: 503, 503, then 404 is GONE after 3 requests and pauses 1 s, 2 s")
    void a_gone_answer_after_transient_failures_is_gone() {
      serveInTurn(
          aResponse().withStatus(503), aResponse().withStatus(503), aResponse().withStatus(404));

      assertThat(presence()).isEqualTo(PostPresence.GONE);

      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @Test
    @DisplayName("AC-CAT-58: 503 every time is UNREACHABLE after 3 requests, without throwing")
    void exhausted_retries_are_unreachable() {
      serve(aResponse().withStatus(503).withBody("busy"));

      assertThat(presence()).isEqualTo(PostPresence.UNREACHABLE);

      assertThat(requests()).isEqualTo(3);
      assertThat(pause.pauses()).containsExactly(ofSeconds(1), ofSeconds(2));
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {400, 429})
    @DisplayName("AC-CAT-58: any other permanent status is UNCONFIRMED after one request")
    void another_permanent_status_is_unconfirmed(int status) {
      serveInTurn(aResponse().withStatus(status), okJson("{\"id\":123}"));

      assertThat(presence()).isEqualTo(PostPresence.UNCONFIRMED);

      assertThat(requests()).isEqualTo(1);
      assertThat(pause.pauses()).isEmpty();
    }

    @Test
    @DisplayName("AC-CAT-58: a 200 body over the size limit is UNCONFIRMED")
    void a_body_over_the_size_limit_is_unconfirmed() {
      serve(okJson(jsonOfLength(SIZE_LIMIT + 1)));

      assertThat(presence()).isEqualTo(PostPresence.UNCONFIRMED);

      assertThat(requests()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-CAT-58: a stop already requested is UNREACHABLE with no request")
    void a_stop_already_requested_is_unreachable_without_a_request() {
      serve(okJson("{\"id\":123}"));

      assertThat(presence(() -> true)).isEqualTo(PostPresence.UNREACHABLE);

      assertThat(requests()).isZero();
      assertThat(pause.pauses()).isEmpty();
    }
  }
}
