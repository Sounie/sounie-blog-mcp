package nz.sounie.blogmcp.catalog.domain.sync;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PageLimitTest {

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 49})
  @DisplayName("AC-CAT-49: up to 49 pages fetched, another page may be fetched")
  void allows_a_fetch_below_the_limit(int pagesFetched) {
    assertThatCode(() -> PageLimit.PER_SYNC.beforeFetch(pagesFetched)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName("AC-CAT-49: with 50 pages fetched, the page limit is reached")
  void the_fifty_first_fetch_reaches_the_page_limit() {
    assertThatThrownBy(() -> PageLimit.PER_SYNC.beforeFetch(50))
        .isInstanceOf(PageLimitReached.class)
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("page limit of 50 pages");
  }

  @Test
  @DisplayName("AC-CAT-49: a limit of one page allows the first fetch only")
  void a_limit_of_one_page_allows_only_the_first_fetch() {
    PageLimit onePage = new PageLimit(1);

    assertThatCode(() -> onePage.beforeFetch(0)).doesNotThrowAnyException();
    assertThatThrownBy(() -> onePage.beforeFetch(1)).isInstanceOf(PageLimitReached.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("AC-CAT-49: a limit below one page is rejected")
  void rejects_a_limit_below_one_page(int pages) {
    assertThatThrownBy(() -> new PageLimit(pages)).isInstanceOf(IllegalArgumentException.class);
  }
}
