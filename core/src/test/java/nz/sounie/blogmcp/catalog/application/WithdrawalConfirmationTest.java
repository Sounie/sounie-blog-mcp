package nz.sounie.blogmcp.catalog.application;

import static nz.sounie.blogmcp.catalog.domain.post.PostSnapshotBuilder.aSnapshot;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.ELEGANT;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.adapter.out.FakeBlogSource;
import nz.sounie.blogmcp.catalog.adapter.out.InMemoryPostRepository;
import nz.sounie.blogmcp.catalog.adapter.out.RecordingEventPublisher;
import nz.sounie.blogmcp.catalog.domain.post.PostId;
import nz.sounie.blogmcp.catalog.domain.post.SourcePostId;
import nz.sounie.blogmcp.catalog.domain.sync.ChangeOrder;
import nz.sounie.blogmcp.catalog.domain.sync.SourceEntry;
import nz.sounie.blogmcp.shared.event.CatalogPostWithdrawn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * AC-CAT-57 (small-cap unit) and AC-CAT-55: the confirmation pass decides which unlisted posts are
 * asked about, in what order, when it ends, and what it withdraws. Post IDs have equal width, so
 * ascending order is the same read as text or as numbers.
 */
class WithdrawalConfirmationTest {

  private final InMemoryPostRepository posts = new InMemoryPostRepository();
  private final RecordingEventPublisher events = new RecordingEventPublisher();
  private final FakeBlogSource source = new FakeBlogSource(ChangeOrder.OLDEST_FIRST);
  private final AtomicBoolean stopRequested = new AtomicBoolean();
  private final SyncStop stop = stopRequested::get;
  private final Listing listing = new Listing();

  private WithdrawalConfirmation confirmation(int cap) {
    return new WithdrawalConfirmation(cap, source, posts, new PostWithdrawals(posts, events), stop);
  }

  private WithdrawalConfirmation confirmation() {
    return confirmation(WithdrawalConfirmation.PER_SYNC);
  }

  private void givenStored(String... sourcePostIds) {
    Stream.of(sourcePostIds)
        .forEach(id -> posts.save(aSnapshot().sourcePostId(id).buildStoredPost()));
  }

  private void givenListed(String... sourcePostIds) {
    Stream.of(sourcePostIds)
        .forEach(
            id -> listing.record(new SourceEntry.Available(aSnapshot().sourcePostId(id).build())));
  }

  private static PostId wpId(String sourcePostId) {
    return new PostId(SOUNIE_WP_ID, new SourcePostId(sourcePostId));
  }

  private static List<PostId> wpIds(String... sourcePostIds) {
    return Stream.of(sourcePostIds).map(WithdrawalConfirmationTest::wpId).toList();
  }

  @Test
  @DisplayName(
      "AC-CAT-55: only unlisted posts of the site are confirmed, in ascending post ID order")
  void confirms_only_the_unlisted_posts_of_the_site_in_ascending_order() {
    givenStored("104", "102", "101", "103");
    posts.save(aSnapshot().on(ELEGANT).sourcePostId("100").buildStoredPost());
    givenListed("101");

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("102", "103", "104"));
    assertThat(source.presenceRequests())
        .as("the run's stop reaches every confirmation")
        .allSatisfy(request -> assertThat(request.stop()).isSameAs(stop));
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(0, 3, 0));
    assertThat(posts.findIdsBySite(SOUNIE_WP_ID)).hasSize(4);
    assertThat(events.events()).isEmpty();
  }

  @Test
  @DisplayName("AC-CAT-57: numeric post IDs of different widths are confirmed in numeric order")
  void numeric_post_ids_of_different_widths_are_in_numeric_order() {
    givenStored("1000", "100", "99", "101");
    givenListed("101");

    confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("99", "100", "1000"));
  }

  @Test
  @DisplayName("AC-CAT-55: a post confirmed gone is withdrawn as no longer listed")
  void withdraws_a_post_confirmed_gone() {
    givenStored("101", "102", "103");
    givenListed("101");
    source.willAnswer(PostPresence.GONE, wpId("102"));

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(1, 1, 0));
    assertThat(posts.findIdsBySite(SOUNIE_WP_ID))
        .containsExactlyInAnyOrderElementsOf(wpIds("101", "103"));
    assertThat(events.eventsOfType(CatalogPostWithdrawn.class))
        .singleElement()
        .satisfies(
            withdrawn -> {
              assertThat(withdrawn.postId()).isEqualTo("sounie-wp:102");
              assertThat(withdrawn.reason()).isEqualTo("NO_LONGER_LISTED");
            });
  }

  @Test
  @DisplayName("AC-CAT-57: at most the cap is confirmed; the rest count as not confirmed")
  void confirms_at_most_the_cap() {
    givenStored("101", "102", "103", "104");
    givenListed("101");

    WithdrawalConfirmation.Tally tally = confirmation(2).confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("102", "103"));
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(0, 2, 1));
  }

  @Test
  @DisplayName("AC-CAT-57: the first unreachable answer ends the pass, and nothing is withdrawn")
  void an_unreachable_answer_ends_the_pass() {
    givenStored("101", "102", "103", "104");
    givenListed("101");
    source.willAnswer(PostPresence.UNREACHABLE, wpId("102"));
    source.willAnswer(PostPresence.GONE, wpId("103"), wpId("104"));

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("102"));
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(0, 0, 3));
    assertThat(posts.findIdsBySite(SOUNIE_WP_ID)).hasSize(4);
    assertThat(events.events()).isEmpty();
  }

  @Test
  @DisplayName("AC-CAT-57: an unconfirmed answer keeps the post and doesn't end the pass")
  void an_unconfirmed_answer_does_not_end_the_pass() {
    givenStored("101", "102", "103");
    givenListed("101");
    source.willAnswer(PostPresence.UNCONFIRMED, wpId("102"));
    source.willAnswer(PostPresence.GONE, wpId("103"));

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("102", "103"));
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(1, 0, 1));
    assertThat(posts.findIdsBySite(SOUNIE_WP_ID))
        .containsExactlyInAnyOrderElementsOf(wpIds("101", "102"));
  }

  @Test
  @DisplayName(
      "AC-CAT-57: a stop ends the pass before the next confirmation; a withdrawal already made"
          + " stays")
  void a_stop_ends_the_pass_before_the_next_confirmation() {
    givenStored("101", "102", "103", "104");
    givenListed("101");
    source.willAnswer(PostPresence.GONE, wpId("102"), wpId("103"), wpId("104"));
    events.onPublish(event -> stopRequested.set(true));

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.confirmedPostIds()).containsExactlyElementsOf(wpIds("102"));
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(1, 0, 2));
    assertThat(posts.findIdsBySite(SOUNIE_WP_ID))
        .containsExactlyInAnyOrderElementsOf(wpIds("101", "103", "104"));
  }

  @Test
  @DisplayName("AC-CAT-57: a stop already requested makes no confirmation")
  void a_stop_already_requested_makes_no_confirmation() {
    givenStored("101", "102", "103");
    givenListed("101");
    stopRequested.set(true);

    WithdrawalConfirmation.Tally tally = confirmation().confirm(SOUNIE_WP, listing);

    assertThat(source.presenceRequests()).isEmpty();
    assertThat(tally).isEqualTo(new WithdrawalConfirmation.Tally(0, 0, 2));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("AC-CAT-57: a cap below 1 is rejected")
  void rejects_a_cap_below_one(int cap) {
    assertThatThrownBy(() -> confirmation(cap)).isInstanceOf(IllegalArgumentException.class);
  }
}
