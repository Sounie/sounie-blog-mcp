package nz.sounie.blogmcp.catalog.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PagingRuleTest {

  private static final int PAGE_SIZE = 100;

  @ParameterizedTest
  @CsvSource({"3, 3", "' 3 ', 3", "0, 0", "-2, 0"})
  void a_usable_reported_total_is_followed(String reported, int expectedTotal) {
    assertThat(PagingRule.from(Optional.of(reported), PAGE_SIZE))
        .isEqualTo(new PagingRule.KnownTotal(expectedTotal));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "many", "3.5"})
  @DisplayName("§3.4 no false completeness: an unusable total means paging until a short page")
  void an_unusable_reported_total_means_until_short_page(String reported) {
    assertThat(PagingRule.from(Optional.of(reported), PAGE_SIZE))
        .isEqualTo(new PagingRule.UntilShortPage(PAGE_SIZE));
  }

  @Test
  @DisplayName("§3.4 no false completeness: a missing total means paging until a short page")
  void a_missing_total_means_until_short_page() {
    assertThat(PagingRule.from(Optional.empty(), PAGE_SIZE))
        .isEqualTo(new PagingRule.UntilShortPage(PAGE_SIZE));
  }

  @Test
  @DisplayName("AC-CAT-2: a known total has more until it has been reached")
  void known_total_has_more_until_reached() {
    PagingRule rule = new PagingRule.KnownTotal(3);

    assertThat(rule.hasMore(2, PAGE_SIZE)).isTrue();
    assertThat(rule.hasMore(3, PAGE_SIZE)).isFalse();
    assertThat(rule.hasMore(4, PAGE_SIZE)).isFalse();
  }

  @Test
  @DisplayName("AC-CAT-3: an empty known total has no more")
  void known_total_of_zero_has_no_more() {
    assertThat(new PagingRule.KnownTotal(0).hasMore(1, 0)).isFalse();
  }

  @Test
  void until_short_page_has_more_after_a_full_page() {
    assertThat(new PagingRule.UntilShortPage(PAGE_SIZE).hasMore(1, PAGE_SIZE)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {PAGE_SIZE - 1, 30, 0})
  void until_short_page_stops_on_a_short_or_empty_page(int received) {
    assertThat(new PagingRule.UntilShortPage(PAGE_SIZE).hasMore(1, received)).isFalse();
  }

  // --- ShortPageEnds (Blogger): a short page ends the listing whatever the wrapped rule says ---

  private static final int FEED_PAGE = 150;
  private static final PagingRule SAYS_MORE = new PagingRule.KnownTotal(3);
  private static final PagingRule SAYS_DONE = new PagingRule.KnownTotal(1);

  @ParameterizedTest
  @ValueSource(ints = {FEED_PAGE - 1, 59, 0})
  @DisplayName("AC-CAT-4: a short page ends the listing even when the total says more")
  void short_page_ends_the_listing_even_when_the_wrapped_rule_says_more(int received) {
    assertThat(SAYS_MORE.hasMore(1, received)).as("wrapped rule alone").isTrue();

    assertThat(new PagingRule.ShortPageEnds(SAYS_MORE, FEED_PAGE).hasMore(1, received)).isFalse();
  }

  @Test
  void full_page_defers_to_the_wrapped_rule_when_it_says_more() {
    assertThat(new PagingRule.ShortPageEnds(SAYS_MORE, FEED_PAGE).hasMore(1, FEED_PAGE)).isTrue();
  }

  @Test
  void full_page_defers_to_the_wrapped_rule_when_it_says_done() {
    assertThat(new PagingRule.ShortPageEnds(SAYS_DONE, FEED_PAGE).hasMore(1, FEED_PAGE)).isFalse();
  }

  @Test
  void a_page_of_exactly_page_size_entries_counts_as_full() {
    PagingRule rule =
        new PagingRule.ShortPageEnds(new PagingRule.UntilShortPage(FEED_PAGE), FEED_PAGE);

    assertThat(rule.hasMore(1, FEED_PAGE)).isTrue();
    assertThat(rule.hasMore(1, FEED_PAGE - 1)).isFalse();
  }

  // --- EmptyPageStalls (Blogger full listing, catalog.md 3.8) ---------------------------------

  private static final PagingRule TOTAL_209 = new PagingRule.KnownTotal(209);

  @Test
  @DisplayName("AC-CAT-51: a short page that isn't empty continues while the total says more")
  void a_non_empty_short_page_gives_the_wrapped_rule_answer_when_it_says_more() {
    assertThat(new PagingRule.EmptyPageStalls(TOTAL_209).hasMore(100, 100)).isTrue();
  }

  @Test
  @DisplayName("AC-CAT-51: a non-empty page that reaches the total ends the listing")
  void a_non_empty_page_gives_the_wrapped_rule_answer_when_it_says_done() {
    assertThat(new PagingRule.EmptyPageStalls(TOTAL_209).hasMore(209, 59)).isFalse();
  }

  @Test
  @DisplayName("AC-CAT-52: an empty page before the reported total stalls the listing")
  void an_empty_page_before_the_total_makes_the_source_unavailable() {
    PagingRule rule = new PagingRule.EmptyPageStalls(TOTAL_209);

    assertThatThrownBy(() -> rule.hasMore(150, 0))
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContainingAll("no entries", "start-index 151", "reported total");
  }

  @Test
  @DisplayName("AC-CAT-52: an empty page of an empty listing ends it without error")
  void an_empty_page_when_the_total_is_zero_ends_the_listing() {
    assertThat(new PagingRule.EmptyPageStalls(new PagingRule.KnownTotal(0)).hasMore(0, 0))
        .isFalse();
  }

  @Test
  @DisplayName("AC-CAT-52: without a usable total, an empty page ends the listing without error")
  void an_empty_page_without_a_usable_total_ends_the_listing() {
    PagingRule rule = new PagingRule.EmptyPageStalls(new PagingRule.UntilShortPage(FEED_PAGE));

    assertThat(rule.hasMore(150, 0)).isFalse();
  }
}
