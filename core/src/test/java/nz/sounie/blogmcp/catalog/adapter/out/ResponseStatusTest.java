package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ResponseStatusTest {

  @Test
  @DisplayName("AC-CAT-48: 200 is OK")
  void two_hundred_is_ok() {
    assertThat(ResponseStatus.of(200)).isEqualTo(ResponseStatus.OK);
  }

  @ParameterizedTest
  @ValueSource(ints = {500, 503, 599})
  @DisplayName("AC-CAT-48: every 5xx is transient")
  void server_errors_are_transient(int status) {
    assertThat(ResponseStatus.of(status)).isEqualTo(ResponseStatus.TRANSIENT);
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 403, 404, 410})
  @DisplayName("AC-CAT-58: 401, 403, 404 and 410 mean gone")
  void unauthorised_forbidden_not_found_and_gone_mean_gone(int status) {
    assertThat(ResponseStatus.of(status)).isEqualTo(ResponseStatus.GONE);
  }

  @ParameterizedTest
  @ValueSource(ints = {201, 204, 301, 400, 402, 405, 408, 429, 499})
  @DisplayName("AC-CAT-48 / AC-CAT-58: anything else, 408 and 429 included, is permanent")
  void every_other_status_is_permanent(int status) {
    assertThat(ResponseStatus.of(status)).isEqualTo(ResponseStatus.PERMANENT);
  }

  @Test
  @DisplayName("AC-CAT-58: a gone status gives a Gone outcome naming the status")
  void a_gone_status_becomes_a_gone_outcome() {
    ReceivedResponse response =
        new ReceivedResponse(
            URI.create("https://blog2.sounie.nz/wp-json/wp/v2/posts/123"),
            404,
            HttpHeaders.of(Map.of(), (name, value) -> true),
            Optional.of("{}".getBytes(StandardCharsets.UTF_8)),
            1024);

    assertThat(response.outcome())
        .isInstanceOfSatisfying(
            AttemptOutcome.Gone.class, gone -> assertThat(gone.reason()).contains("HTTP 404"));
  }
}
