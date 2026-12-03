package nz.sounie.blogmcp.app;

import static nz.sounie.blogmcp.app.mcp.McpResults.isError;
import static nz.sounie.blogmcp.app.mcp.McpResults.request;
import static nz.sounie.blogmcp.app.mcp.McpResults.results;
import static nz.sounie.blogmcp.catalog.adapter.out.FakeBlogSource.page;
import static nz.sounie.blogmcp.catalog.domain.post.PostSnapshotBuilder.aSnapshot;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.ELEGANT_DEFINITION;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_DEFINITION;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_ID;
import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import nz.sounie.blogmcp.app.mcp.BlogMcpTools;
import nz.sounie.blogmcp.app.mcp.SiteChoices;
import nz.sounie.blogmcp.catalog.adapter.out.FakeBlogSource;
import nz.sounie.blogmcp.catalog.adapter.out.FixedSiteDirectory;
import nz.sounie.blogmcp.catalog.domain.site.Platform;
import nz.sounie.blogmcp.catalog.domain.site.SyncInterval;
import nz.sounie.blogmcp.catalog.domain.sync.ChangeOrder;
import nz.sounie.blogmcp.catalog.domain.sync.SourceEntry;
import nz.sounie.blogmcp.search.adapter.out.FakeEmbedder;
import nz.sounie.blogmcp.search.adapter.out.FakeTokenCounter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AC-APP-80 and AC-APP-81: a search answers at once while the refresh it requested indexes, and a
 * refresh that runs out of time saves the post in flight and leaves the rest. In-process: the real
 * {@code Wiring} on a temporary data directory, the real {@link ExecutorJobTimer}, {@link
 * RefreshRequests} and tools; fakes of our own ports for the blogs and the model; a settable clock.
 * The passage embedder blocks on a latch while it embeds the first new post; queries answer at
 * once. Nothing sleeps to pass time; every wait is a latch or a poll bounded at 5 s.
 */
class SearchTriggeredRefreshTest {

  private static final Duration WAIT = Duration.ofSeconds(5);
  private static final Instant STARTUP = Instant.parse("2026-12-03T10:00:00Z");
  private static final String TOPIC = "kakapo parrots";

  @TempDir Path dataDirectory;

  private final SettableClock clock = new SettableClock(STARTUP);
  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private final PrintStream errors = new PrintStream(stderr, true, StandardCharsets.UTF_8);
  private final FakeBlogSource wordPress = new FakeBlogSource(ChangeOrder.OLDEST_FIRST);
  private final FakeBlogSource blogger = new FakeBlogSource(ChangeOrder.NEWEST_FIRST);
  private final CountDownLatch embeddingFirstNewPost = new CountDownLatch(1);
  private final CountDownLatch releaseEmbedder = new CountDownLatch(1);
  private final AtomicBoolean blockNextNewPost = new AtomicBoolean(true);
  private final FakeEmbedder embedder =
      new FakeEmbedder()
          .beforeEachPassageCall(
              passages -> {
                boolean newPost =
                    passages.stream()
                        .anyMatch(p -> p.text().toLowerCase(Locale.ROOT).contains("kakapo"));
                if (newPost && blockNextNewPost.getAndSet(false)) {
                  embeddingFirstNewPost.countDown();
                  awaitQuietly(releaseEmbedder);
                }
              });
  private final ExecutorJobTimer timer = new ExecutorJobTimer();

  private Wiring wiring;
  private RefreshRequests refreshes;
  private BlogMcpTools tools;

  @AfterEach
  void stopTheJob() {
    releaseEmbedder.countDown();
    timer.awaitStopped(WAIT);
  }

  private static SourceEntry post(String id, String title, String body) {
    Instant updated = Instant.parse("2026-11-0" + id + "T00:00:00Z");
    return new SourceEntry.Available(
        aSnapshot()
            .sourcePostId(id)
            .title(title)
            .body(body)
            .publishedAt(updated)
            .updatedAt(updated)
            .build());
  }

  private static final SourceEntry A = post("1", "Roses", "Roses are a post about gardens.");
  private static final SourceEntry B =
      post("2", "Kakapo", "Kakapo parrots nest on the forest floor.");
  private static final SourceEntry C = post("3", "Kakapo food", "Kakapo parrots eat rimu fruit.");
  private static final SourceEntry D =
      post("4", "Kakapo song", "Kakapo parrots boom at night in spring.");

  /**
   * Given a completed startup run at 10:00 over post A (sounie-wp; elegant lists nothing), with the
   * real timer, refresh requests and tools wired as in {@code Main}.
   */
  private void givenACompletedStartupRunOverPostA() throws InterruptedException {
    wordPress.willServe(SOUNIE_WP_ID, page(A));
    Adapters adapters =
        new Adapters(
            Map.of(Platform.WORDPRESS, wordPress, Platform.BLOGGER, blogger),
            embedder,
            embedder,
            FakeTokenCounter.perWord(1),
            clock);
    wiring =
        Wiring.assemble(
            dataDirectory,
            FixedSiteDirectory.of(SOUNIE_WP_DEFINITION, ELEGANT_DEFINITION),
            adapters,
            errors,
            new StopRequest());
    refreshes = wiring.refreshesOn(timer);
    tools =
        new BlogMcpTools(
            wiring.searchPosts(),
            wiring.getPost(),
            SiteChoices.of(List.of("sounie-wp", "elegant")),
            errors,
            error -> {},
            refreshes::request);
    refreshes.schedule(SyncInterval.DEFAULT);
    awaitTheJobThreadIdle();
    assertThat(wiring.getPost().byId("sounie-wp:1")).as("post A after startup").isPresent();
  }

  @Test
  @DisplayName(
      "AC-APP-80: a search answers at once while its refresh indexes; a follow-up search finds the"
          + " new post")
  void a_search_answers_at_once_and_a_follow_up_search_finds_the_new_post() throws Exception {
    givenACompletedStartupRunOverPostA();
    int beforeRefresh = stderrLength();
    wordPress.willServe(SOUNIE_WP_ID, page(A, B));
    clock.set(STARTUP.plus(Duration.ofMinutes(5)));

    assertThat(search(TOPIC)).as("the first search").doesNotContain("sounie-wp:2");
    assertThat(embeddingFirstNewPost.await(WAIT.toSeconds(), TimeUnit.SECONDS))
        .as("the refresh started and is embedding B")
        .isTrue();

    List<String> whileRefreshing =
        CompletableFuture.supplyAsync(() -> search(TOPIC)).get(2, TimeUnit.SECONDS);
    assertThat(whileRefreshing).as("a search during the refresh").doesNotContain("sounie-wp:2");

    releaseEmbedder.countDown();
    awaitIndexFiles(2);
    awaitTheJobThreadIdle();

    assertThat(search(TOPIC)).as("the follow-up search").first().isEqualTo("sounie-wp:2");
    assertThat(catalogLinesSince(beforeRefresh))
        .as("the refresh's stderr lines: only B's site, synced INCREMENTAL")
        .singleElement()
        .asString()
        .contains("INCREMENTAL sync of sounie-wp");
    assertThat(stderrSince(beforeRefresh))
        .as("no site was upgraded to a reconcile")
        .doesNotContain("RECONCILE");

    int beforeQuietRefresh = stderrLength();
    int fetchesBeforeQuietRefresh = wordPress.requests().size();
    clock.set(STARTUP.plus(Duration.ofMinutes(10)));
    search(TOPIC);
    awaitTheJobThreadIdle();

    assertThat(wordPress.requests())
        .as("the quiet refresh ran: one more sounie-wp fetch")
        .hasSize(fetchesBeforeQuietRefresh + 1);
    assertThat(stderrSince(beforeQuietRefresh))
        .as("a refresh that found nothing new writes nothing")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "AC-APP-81: a refresh that runs out of time saves the post in flight and leaves the rest")
  void a_refresh_out_of_time_saves_the_post_in_flight_and_leaves_the_rest() throws Exception {
    givenACompletedStartupRunOverPostA();
    wordPress.willServe(SOUNIE_WP_ID, page(B), page(C), page(D));
    Instant refreshStart = STARTUP.plus(Duration.ofMinutes(5));
    clock.set(refreshStart);
    search(TOPIC);
    assertThat(embeddingFirstNewPost.await(WAIT.toSeconds(), TimeUnit.SECONDS))
        .as("the refresh started and is embedding B")
        .isTrue();

    clock.set(refreshStart.plusSeconds(5));
    releaseEmbedder.countDown();
    awaitTheJobThreadIdle();

    assertThat(wiring.getPost().byId("sounie-wp:2")).as("B in the catalog").isPresent();
    assertThat(wiring.getPost().byId("sounie-wp:3")).as("C in the catalog").isEmpty();
    assertThat(wiring.getPost().byId("sounie-wp:4")).as("D in the catalog").isEmpty();
    assertThat(search(TOPIC))
        .as("indexed posts")
        .contains("sounie-wp:2")
        .doesNotContain("sounie-wp:3", "sounie-wp:4");
    assertThat(jsonFilesIn(indexDirectory())).as("index files (A and B)").hasSize(2);
    assertThat(filesEndingIn(".tmp")).as("temporary files left behind").isEmpty();
    assertThat(stderr()).contains("sync of sounie-wp STOPPED");

    clock.set(refreshStart.plus(Duration.ofMinutes(5)).plusSeconds(5));
    search(TOPIC);
    awaitTheJobThreadIdle();

    assertThat(wiring.getPost().byId("sounie-wp:3")).as("C in the catalog").isPresent();
    assertThat(wiring.getPost().byId("sounie-wp:4")).as("D in the catalog").isPresent();
    assertThat(search(TOPIC))
        .as("indexed posts after the next refresh")
        .contains("sounie-wp:2", "sounie-wp:3", "sounie-wp:4");
  }

  /** Calls search_posts through its handler, as the SDK would; the post IDs in rank order. */
  private List<String> search(String query) {
    CallToolResult result =
        tools
            .searchPosts()
            .callHandler()
            .apply(null, request("search_posts", Map.of("query", query)));
    assertThat(isError(result)).as("search_posts failed: %s", result).isFalse();
    return results(result).stream().map(match -> (String) match.get("postId")).toList();
  }

  /**
   * Waits until the job thread has finished everything handed to it so far: a one-off task queued
   * now runs only after them (runs never overlap, AC-APP-78).
   */
  private void awaitTheJobThreadIdle() throws InterruptedException {
    CountDownLatch idle = new CountDownLatch(1);
    timer.runOnce(idle::countDown);
    assertThat(idle.await(WAIT.toSeconds(), TimeUnit.SECONDS))
        .as("the job thread is idle")
        .isTrue();
  }

  /** Polls, for at most 5 s, until sounie-wp's index holds this many post files. */
  private void awaitIndexFiles(int count) throws IOException, InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (jsonFilesIn(indexDirectory()).size() < count && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertThat(jsonFilesIn(indexDirectory())).as("index files").hasSize(count);
  }

  private String stderr() {
    return stderr.toString(StandardCharsets.UTF_8);
  }

  private int stderrLength() {
    return stderr().length();
  }

  private String stderrSince(int mark) {
    return stderr().substring(mark);
  }

  private List<String> catalogLinesSince(int mark) {
    return stderrSince(mark).lines().filter(line -> line.startsWith("catalog:")).toList();
  }

  /** The profile subtree of the index for sounie-wp, as {@code CleanStopTest} finds it. */
  private Path indexDirectory() {
    return dataDirectory.resolve("search/indexes/onnx-bge-small-en-v1.5-q-v1/sounie-wp");
  }

  /** The JSON files directly in a directory; none if it does not exist. */
  private static List<Path> jsonFilesIn(Path directory) throws IOException {
    if (!Files.isDirectory(directory)) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(directory)) {
      return files.filter(file -> file.toString().endsWith(".json")).toList();
    }
  }

  private List<Path> filesEndingIn(String suffix) throws IOException {
    try (Stream<Path> files = Files.walk(dataDirectory)) {
      return files.filter(file -> file.toString().endsWith(suffix)).toList();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(WAIT.toSeconds() * 2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
