package nz.sounie.blogmcp.search.adapter.out.embedding.gemma2.onnx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import nz.sounie.blogmcp.search.domain.embedding.ImagePixels;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IntermediateSizeTest {

  /** 48 × 349,525 × 3 = 50,331,600 samples: the tallest 48-wide intermediate within 48 MiB. */
  private static final int TALLEST_WITHIN_BOUND = 349_525;

  @Test
  @DisplayName("AC-SRCH-65: an intermediate image at the 48 MiB bound is accepted")
  void accepts_an_intermediate_image_within_the_bound() {
    assertThat(new IntermediateSize(48, TALLEST_WITHIN_BOUND).samples())
        .isEqualTo(48 * TALLEST_WITHIN_BOUND * 3);
  }

  @Test
  @DisplayName("AC-SRCH-65: an intermediate image over the 48 MiB bound is refused")
  void refuses_an_intermediate_image_over_the_bound() {
    assertThatThrownBy(() -> new IntermediateSize(48, TALLEST_WITHIN_BOUND + 1))
        .isInstanceOf(ImageTooLargeToResize.class);
  }

  @Test
  @DisplayName("AC-SRCH-65: a size whose sample count overflows an int is refused, not wrapped")
  void refuses_a_size_whose_sample_count_overflows_an_int() {
    assertThatThrownBy(() -> new IntermediateSize(48, (int) ImagePixels.MAX_PIXELS))
        .isInstanceOf(ImageTooLargeToResize.class)
        .hasMessageContaining("48 x 16777216");
  }

  /**
   * AC-SRCH-89: the extreme sizes {@code ImageDecoding} admits (both sides at least 64 px, at most
   * 16,777,216 pixels) all resize within the bound, so {@link ImageTooLargeToResize} is unreachable
   * for a decoded image (search.md 3.9).
   */
  @ParameterizedTest(name = "{0} x {1}")
  @CsvSource({"64, 262144", "262144, 64", "4096, 4096", "64, 64", "17984, 64", "64, 17984"})
  @DisplayName("AC-SRCH-89: no image the decoder accepts is too large for the resize")
  void no_decoder_accepted_size_is_too_large_to_resize(int width, int height) {
    assertThatCode(() -> new IntermediateSize(TargetSize.of(width, height).width(), height))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName(
      "AC-SRCH-89: a size under 16 megapixels but under 64 px wide still exceeds the bound")
  void a_narrow_image_the_decoder_would_reject_still_exceeds_the_bound() {
    int width = 47;
    int height = 356_962;

    assertThat((long) width * height).isLessThanOrEqualTo(ImagePixels.MAX_PIXELS);
    assertThatThrownBy(() -> new IntermediateSize(TargetSize.of(width, height).width(), height))
        .isInstanceOf(ImageTooLargeToResize.class);
  }
}
