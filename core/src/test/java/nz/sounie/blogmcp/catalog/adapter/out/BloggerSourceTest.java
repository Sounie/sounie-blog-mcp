package nz.sounie.blogmcp.catalog.adapter.out;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.ELEGANT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.application.PostPresence;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.catalog.domain.post.BodyCompleteness;
import nz.sounie.blogmcp.catalog.domain.post.PostSnapshot;
import nz.sounie.blogmcp.catalog.domain.post.SourcePostId;
import nz.sounie.blogmcp.catalog.domain.post.Tag;
import nz.sounie.blogmcp.catalog.domain.sync.ChangeOrder;
import nz.sounie.blogmcp.catalog.domain.sync.PageCursor;
import nz.sounie.blogmcp.catalog.domain.sync.SourceEntry;
import nz.sounie.blogmcp.catalog.domain.sync.SourcePage;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class BloggerSourceTest {

  private static final String FEED = "/feeds/posts/default";

  /** WireMock's own gzip is off, so each test serves exactly the coding it names (3.10). */
  @RegisterExtension
  static final WireMockExtension bloggerFeed =
      WireMockExtension.newInstance()
          .options(wireMockConfig().dynamicPort().gzipDisabled(true))
          .build();

  private final RecordingPause pause = new RecordingPause();
  private BloggerSource source;

  /** Production limits and retry policy, with pauses recorded instead of slept. */
  @BeforeEach
  void setUp() {
    source =
        new BloggerSource(
            new JsonHttp(JsonHttp.defaultClient(), HttpLimits.SYNC, RetryPolicy.SYNC, pause),
            new JsoupHtmlToText(),
            site -> URI.create(bloggerFeed.baseUrl()));
  }

  private void stubFeed(String body) {
    bloggerFeed.stubFor(get(urlPathEqualTo(FEED)).willReturn(okJson(body)));
  }

  private SourcePage fetchFirstPage() {
    return source.fetch(ELEGANT, Optional.empty(), PageCursor.first(), SyncStop.NEVER);
  }

  private static PostSnapshot snapshotOf(SourceEntry entry) {
    assertThat(entry).isInstanceOf(SourceEntry.Available.class);
    return ((SourceEntry.Available) entry).snapshot();
  }

  @Test
  void returns_changes_newest_first() {
    assertThat(source.changeOrder()).isEqualTo(ChangeOrder.NEWEST_FIRST);
  }

  @Test
  void maps_a_recorded_summary_feed_entry_to_a_summary_snapshot() {
    stubFeed(Fixtures.read("blogger/feed-recorded.json"));

    SourcePage page = fetchFirstPage();

    assertThat(page.entries()).hasSize(2);
    PostSnapshot first = snapshotOf(page.entries().getFirst());
    assertThat(first.id().external()).isEqualTo("elegant:371460637286630063");
    assertThat(first.url().value())
        .isEqualTo(
            URI.create(
                "https://blog.elegant-solutions.london/2026/03/experiences-with-microservices.html"));
    assertThat(first.title().value())
        .isEqualTo("Fresh posts about experiences developing and maintaining microservices");
    assertThat(first.completeness()).isEqualTo(BodyCompleteness.SUMMARY);
    assertThat(first.body().text())
        .startsWith("In March 2026 I got caught up in the 10% workforce reduction")
        .doesNotContain("&nbsp;");
    assertThat(first.tags())
        .extracting(Tag::value)
        .containsExactlyInAnyOrder("Atlassian 1600", "Fresh blogs", "March 2026");
    assertThat(snapshotOf(page.entries().get(1)).id().external())
        .isEqualTo("elegant:3145279241138581814");
  }

  @Test
  @DisplayName("AC-CAT-61: a gzip feed page gives the same page as the uncompressed one")
  void a_gzip_feed_page_maps_as_the_uncompressed_one() {
    String feed = Fixtures.read("blogger/feed-recorded.json");
    stubFeed(feed);
    SourcePage uncompressed = fetchFirstPage();
    assertThat(uncompressed.hasMore()).isTrue();

    bloggerFeed.resetAll();
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json; charset=UTF-8")
                    .withHeader("Content-Encoding", "gzip")
                    .withBody(GzipBytes.of(feed))));
    SourcePage gzipped = fetchFirstPage();

    assertThat(gzipped).isEqualTo(uncompressed);
  }

  @Test
  @DisplayName("AC-CAT-7: Blogger timestamps with an offset are converted to UTC")
  void reads_timestamps_with_their_offset_as_utc_instants() {
    stubFeed(Fixtures.read("blogger/feed-recorded.json"));

    List<SourceEntry> entries = fetchFirstPage().entries();

    PostSnapshot first = snapshotOf(entries.getFirst());
    assertThat(first.publishedAt()).isEqualTo(Instant.parse("2026-03-23T20:53:00.001Z"));
    assertThat(first.updatedAt()).isEqualTo(Instant.parse("2026-03-23T20:53:30.835Z"));
    PostSnapshot second = snapshotOf(entries.get(1));
    assertThat(second.publishedAt()).isEqualTo(Instant.parse("2021-10-06T20:38:00.004Z"));
  }

  @Test
  @DisplayName("Q1: content, when present, gives a FULL body; otherwise the summary is used")
  void uses_content_as_a_full_body_and_falls_back_to_summary() {
    stubFeed(Fixtures.read("blogger/feed-with-content.json"));

    List<SourceEntry> entries = fetchFirstPage().entries();

    PostSnapshot withContent = snapshotOf(entries.getFirst());
    assertThat(withContent.completeness()).isEqualTo(BodyCompleteness.FULL);
    assertThat(withContent.body().text())
        .containsSubsequence(
            "In March 2026 I got caught up", "\n\n", "This is the <full> text of the post.")
        .doesNotContain("<p>");
    assertThat(snapshotOf(entries.get(1)).completeness()).isEqualTo(BodyCompleteness.SUMMARY);
  }

  @Test
  @DisplayName("AC-CAT-9: Blogger labels become tags")
  void labels_become_case_insensitively_unique_tags() {
    stubFeed(Fixtures.read("blogger/feed-labels.json"));

    PostSnapshot snapshot = snapshotOf(fetchFirstPage().entries().getFirst());

    assertThat(snapshot.tags()).extracting(Tag::value).containsExactly("DDD", "Java");
  }

  @Test
  @DisplayName("AC-CAT-3: an empty Blogger feed needs exactly one request")
  void empty_feed_needs_one_request_and_has_no_more_pages() {
    stubFeed(Fixtures.read("blogger/feed-empty.json"));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).isEmpty();
    bloggerFeed.verify(1, getRequestedFor(urlPathEqualTo(FEED)));
  }

  @Test
  @DisplayName("AC-CAT-4: Blogger paging by start-index")
  void pages_by_start_index_until_total_results_are_read() {
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .withQueryParam("start-index", equalTo("1"))
            .willReturn(okJson(Fixtures.bloggerFeed(209, 1, 1, 150))));
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .withQueryParam("start-index", equalTo("151"))
            .willReturn(okJson(Fixtures.bloggerFeed(209, 151, 151, 59))));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).hasSize(209);
    assertThat(snapshotOf(entries.getFirst()).id().external()).isEqualTo("elegant:9000001");
    assertThat(snapshotOf(entries.getLast()).id().external()).isEqualTo("elegant:9000209");
    for (String startIndex : List.of("1", "151")) {
      bloggerFeed.verify(
          1,
          getRequestedFor(urlPathEqualTo(FEED))
              .withQueryParam("alt", equalTo("json"))
              .withQueryParam("max-results", equalTo("150"))
              .withQueryParam("start-index", equalTo(startIndex)));
    }
    bloggerFeed.verify(2, getRequestedFor(urlPathEqualTo(FEED)));
  }

  @Test
  @DisplayName("AC-CAT-5: updated-min carries an explicit UTC offset")
  void sends_changed_since_with_an_explicit_utc_offset_ordered_by_update() {
    stubFeed(Fixtures.read("blogger/feed-empty.json"));

    source.fetch(
        ELEGANT,
        Optional.of(Instant.parse("2026-09-20T00:20:47Z")),
        PageCursor.first(),
        SyncStop.NEVER);

    bloggerFeed.verify(
        getRequestedFor(urlPathEqualTo(FEED))
            .withQueryParam("updated-min", matching("2026-09-20T00:20:47(\\.0+)?(Z|\\+00:00)"))
            .withQueryParam("orderby", equalTo("updated")));
  }

  @Test
  @DisplayName("AC-CAT-1: a full fetch sends no updated-min")
  void full_fetch_sends_no_changed_since() {
    stubFeed(Fixtures.read("blogger/feed-empty.json"));

    fetchFirstPage();

    bloggerFeed.verify(
        getRequestedFor(urlPathEqualTo(FEED)).withQueryParam("updated-min", absent()));
  }

  @Test
  @DisplayName("AC-CAT-6: an html title becomes plain text")
  void title_markup_is_stripped_and_entities_decoded() {
    stubFeed(Fixtures.read("blogger/feed-title-markup.json"));

    PostSnapshot snapshot = snapshotOf(fetchFirstPage().entries().getFirst());

    assertThat(snapshot.title().value()).isEqualTo("Hello World & more");
  }

  @Test
  @DisplayName("AC-CAT-6: a text title is literal and kept as written")
  void text_title_is_taken_literally() {
    stubFeed(Fixtures.read("blogger/feed-title-text-literal.json"));

    PostSnapshot snapshot = snapshotOf(fetchFirstPage().entries().getFirst());

    assertThat(snapshot.title().value()).isEqualTo("Generics: List<String> & co");
  }

  @ParameterizedTest(name = "{1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "application/json|{}",
        "application/json|{\"feed\":{\"entry\":{}}}",
        "text/html|<html><body>Blog not found</body></html>"
      })
  @DisplayName(
      "§3.4 no false completeness: a 200 response without a usable feed is SourceUnavailable")
  void a_successful_response_without_a_feed_object_makes_the_source_unavailable(
      String contentType, String body) {
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", contentType)
                    .withBody(body)));

    assertThatThrownBy(this::fetchFirstPage).isInstanceOf(SourceUnavailable.class);
    // AC-CAT-46: a wrongly shaped feed is not retried.
    bloggerFeed.verify(1, getRequestedFor(urlPathEqualTo(FEED)));
    assertThat(pause.pauses()).isEmpty();
  }

  private void stubFeedPage(String startIndex, String body) {
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .withQueryParam("start-index", equalTo(startIndex))
            .willReturn(okJson(body)));
  }

  @Test
  @DisplayName(
      "§3.4 no false completeness: without totalResults, paging continues after a full page")
  void without_a_total_keeps_paging_until_a_short_page() {
    stubFeedPage("1", Fixtures.bloggerFeedWithTotalField("", 1, 1, 150));
    stubFeedPage("151", Fixtures.bloggerFeedWithTotalField("", 151, 151, 59));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).hasSize(209);
    bloggerFeed.verify(2, getRequestedFor(urlPathEqualTo(FEED)));
  }

  @Test
  void http_error_makes_the_source_unavailable() {
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED)).willReturn(aResponse().withStatus(503).withBody("busy")));

    assertThatThrownBy(this::fetchFirstPage)
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("503");
  }

  // --- resilient sync HTTP (phase 3, catalog.md 3.7): wiring through JsonHttp ------------------

  @Test
  @DisplayName("AC-CAT-44: the feed request is retried after a 503")
  void retries_the_feed_after_a_server_error() {
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .inScenario("feed")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(503).withBody("busy"))
            .willSetStateTo("recovered"));
    bloggerFeed.stubFor(
        get(urlPathEqualTo(FEED))
            .inScenario("feed")
            .whenScenarioStateIs("recovered")
            .willReturn(okJson(Fixtures.bloggerFeed(2, 1, 1, 2))));

    SourcePage page = fetchFirstPage();

    assertThat(page.entries()).hasSize(2);
    bloggerFeed.verify(2, getRequestedFor(urlPathEqualTo(FEED)));
    assertThat(pause.pauses()).containsExactly(Duration.ofSeconds(1));
  }

  @Test
  @DisplayName("AC-CAT-50: the source passes its stop to the request")
  void a_requested_stop_reaches_the_request() {
    stubFeed(Fixtures.bloggerFeed(2, 1, 1, 2));

    assertThatThrownBy(
            () -> source.fetch(ELEGANT, Optional.empty(), PageCursor.first(), () -> true))
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContaining("not retried: stop requested");

    bloggerFeed.verify(0, getRequestedFor(urlPathEqualTo(FEED)));
  }

  // --- short Blogger page (phase 4, catalog.md 3.8) ------------------------------------------

  private static final Optional<Instant> CHANGED_SINCE =
      Optional.of(Instant.parse("2026-09-20T00:20:47Z"));

  private void verifyRequestsAt(String... startIndexes) {
    for (String startIndex : startIndexes) {
      bloggerFeed.verify(
          1,
          getRequestedFor(urlPathEqualTo(FEED)).withQueryParam("start-index", equalTo(startIndex)));
    }
    bloggerFeed.verify(startIndexes.length, getRequestedFor(urlPathEqualTo(FEED)));
  }

  private static List<String> externalIdsOf(List<SourceEntry> entries) {
    return entries.stream().map(entry -> snapshotOf(entry).id().external()).toList();
  }

  @Test
  @DisplayName(
      "AC-CAT-51: a short page doesn't end a full listing while the reported total says more")
  void a_short_page_does_not_end_a_full_listing_before_the_total() {
    stubFeedPage("1", Fixtures.bloggerFeed(209, 1, 1, 100));
    stubFeedPage("101", Fixtures.bloggerFeed(209, 101, 101, 109));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(externalIdsOf(entries)).hasSize(209).doesNotHaveDuplicates();
    verifyRequestsAt("1", "101");
  }

  @Test
  @DisplayName(
      "AC-CAT-51: the recorded 2-entry page reporting 209 has a next page at start-index 3")
  void the_recorded_short_page_continues_after_the_entries_received() {
    stubFeed(Fixtures.read("blogger/feed-recorded.json"));

    assertThat(fetchFirstPage().next()).contains(new PageCursor(3));
  }

  static Stream<Arguments> emptyPages() {
    return Stream.of(
        Arguments.of("no entry key", Fixtures.bloggerFeedWithoutEntries(209, 151)),
        Arguments.of("an empty entry array", Fixtures.bloggerFeed(209, 151, 151, 0)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("emptyPages")
  @DisplayName(
      "AC-CAT-52: an empty page before the reported total makes the source unavailable, after one"
          + " request")
  void an_empty_page_before_the_total_stalls_the_full_listing(String kind, String emptyPage) {
    stubFeedPage("1", Fixtures.bloggerFeed(209, 1, 1, 150));
    stubFeedPage("151", emptyPage);

    assertThatThrownBy(() -> Fixtures.fetchAll(source, ELEGANT, Optional.empty()))
        .isInstanceOf(SourceUnavailable.class)
        .hasMessageContainingAll("no entries", "start-index 151", "reported total");

    verifyRequestsAt("1", "151");
    assertThat(pause.pauses()).as("not retried").isEmpty();
  }

  @Test
  @DisplayName("AC-CAT-52: an empty first page reporting 5 makes the first fetch unavailable")
  void an_empty_first_page_before_the_total_stalls_the_full_listing() {
    stubFeedPage("1", Fixtures.bloggerFeedWithoutEntries(5, 1));

    assertThatThrownBy(this::fetchFirstPage).isInstanceOf(SourceUnavailable.class);

    verifyRequestsAt("1");
  }

  @Test
  @DisplayName("AC-CAT-53: a full page that reaches the reported total ends the listing")
  void a_full_page_that_reaches_the_total_needs_one_request() {
    stubFeedPage("1", Fixtures.bloggerFeed(150, 1, 1, 150));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).hasSize(150);
    verifyRequestsAt("1");
  }

  @Test
  @DisplayName("AC-CAT-53: a growing reported total is followed, page by page")
  void a_growing_total_is_followed() {
    stubFeedPage("1", Fixtures.bloggerFeed(209, 1, 1, 150));
    stubFeedPage("151", Fixtures.bloggerFeed(220, 151, 151, 59));
    stubFeedPage("210", Fixtures.bloggerFeed(220, 210, 210, 11));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(externalIdsOf(entries)).hasSize(220).doesNotHaveDuplicates();
    verifyRequestsAt("1", "151", "210");
  }

  @Test
  @DisplayName("AC-CAT-53: a shrinking reported total that is reached ends the listing")
  void a_shrinking_total_that_is_reached_ends_the_listing() {
    stubFeedPage("1", Fixtures.bloggerFeed(209, 1, 1, 150));
    stubFeedPage("151", Fixtures.bloggerFeed(180, 151, 151, 30));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).hasSize(180);
    verifyRequestsAt("1", "151");
  }

  static Stream<Arguments> unusableTotals() {
    return Stream.of(
        Arguments.of("missing", ""),
        Arguments.of("empty", "\"openSearch$totalResults\":{\"$t\":\"\"},"),
        Arguments.of("many", "\"openSearch$totalResults\":{\"$t\":\"many\"},"));
  }

  @ParameterizedTest(name = "total {0}")
  @MethodSource("unusableTotals")
  @DisplayName(
      "AC-CAT-53: without a usable total, a full listing pages until an empty page, which ends it"
          + " without error")
  void without_a_usable_total_an_empty_page_ends_the_full_listing(String kind, String totalMember) {
    stubFeedPage("1", Fixtures.bloggerFeedWithTotalField(totalMember, 1, 1, 150));
    stubFeedPage("151", Fixtures.bloggerFeedWithTotalField(totalMember, 151, 151, 0));

    List<SourceEntry> entries = Fixtures.fetchAll(source, ELEGANT, Optional.empty());

    assertThat(entries).hasSize(150);
    verifyRequestsAt("1", "151");
  }

  @Test
  @DisplayName("AC-CAT-54: a short page still ends a changes listing, whatever the total says")
  void a_short_page_ends_a_changes_listing() {
    stubFeed(Fixtures.bloggerFeed(209, 1, 1, 2));

    SourcePage page = source.fetch(ELEGANT, CHANGED_SINCE, PageCursor.first(), SyncStop.NEVER);

    assertThat(page.entries()).hasSize(2);
    assertThat(page.hasMore()).isFalse();
    verifyRequestsAt("1");
  }

  @Test
  @DisplayName("AC-CAT-54: an empty page ends a changes listing without error")
  void an_empty_page_ends_a_changes_listing_without_error() {
    stubFeed(Fixtures.bloggerFeedWithoutEntries(209, 1));

    SourcePage page = source.fetch(ELEGANT, CHANGED_SINCE, PageCursor.first(), SyncStop.NEVER);

    assertThat(page.entries()).isEmpty();
    assertThat(page.hasMore()).isFalse();
  }

  // --- withdrawal confirmation (phase 4, catalog.md 3.9) -------------------------------------

  @ParameterizedTest(name = "HTTP {0} -> {1}")
  @CsvSource({"404, GONE", "200, PRESENT"})
  @DisplayName("AC-CAT-59: Blogger confirms a post with one GET of its feed entry")
  void confirms_a_post_at_its_own_feed_entry(int status, PostPresence expected) {
    String entry = FEED + "/371460637286630063";
    bloggerFeed.stubFor(
        get(urlPathEqualTo(entry))
            .willReturn(aResponse().withStatus(status).withBody("{\"entry\":{}}")));

    PostPresence presence =
        source.presenceOf(ELEGANT, new SourcePostId("371460637286630063"), SyncStop.NEVER);

    assertThat(presence).isEqualTo(expected);
    bloggerFeed.verify(
        1, getRequestedFor(urlPathEqualTo(entry)).withQueryParam("alt", equalTo("json")));
    assertThat(bloggerFeed.getAllServeEvents()).as("no other request").hasSize(1);
  }
}
