package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;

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
  @ValueSource(ints = {201, 204, 301, 400, 404, 408, 429, 499})
  @DisplayName("AC-CAT-48: anything else, 408 and 429 included, is permanent")
  void every_other_status_is_permanent(int status) {
    assertThat(ResponseStatus.of(status)).isEqualTo(ResponseStatus.PERMANENT);
  }
}
