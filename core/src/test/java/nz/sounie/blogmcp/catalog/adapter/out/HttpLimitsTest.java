package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpLimitsTest {

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  @DisplayName("AC-CAT-48: rejects a zero or negative attempt timeout")
  void rejects_a_timeout_that_is_not_positive(long millis) {
    assertThatThrownBy(() -> new HttpLimits(Duration.ofMillis(millis), 1024))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("AC-CAT-48: rejects a size limit below 1 byte")
  void rejects_a_size_limit_below_one_byte(int maxBodyBytes) {
    assertThatThrownBy(() -> new HttpLimits(Duration.ofMillis(500), maxBodyBytes))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
