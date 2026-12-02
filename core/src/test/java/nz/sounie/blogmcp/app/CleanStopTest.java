package nz.sounie.blogmcp.app;

import static nz.sounie.blogmcp.catalog.adapter.out.FakeBlogSource.page;
import static nz.sounie.blogmcp.catalog.domain.post.PostSnapshotBuilder.aSnapshot;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_DEFINITION;
import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_ID;
import static nz.sounie.blogmcp.search.domain.query.SearchQueryBuilder.aQuery;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.adapter.out.FakeBlogSource;
import nz.sounie.blogmcp.catalog.adapter.out.FixedSiteDirectory;
import nz.sounie.blogmcp.catalog.domain.site.Platform;
import nz.sounie.blogmcp.catalog.domain.sync.ChangeOrder;
import nz.sounie.blogmcp.catalog.domain.sync.SourceEntry;
import nz.sounie.blogmcp.search.adapter.out.FakeEmbedder;
import nz.sounie.blogmcp.search.adapter.out.FakeTokenCounter;
import nz.sounie.blogmcp.search.domain.index.PostMatch;
import nz.sounie.blogmcp.shared.job.StopSignal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AC-APP-68: closing stdin while a post is being indexed saves that post and no other; the next
 * session finishes the rest. Real {@code Wiring} on a temporary data directory, the real {@link
 * ExecutorJobTimer} and {@link ShutdownSequence}; fakes of our own ports for the blog and the
 * model.
 */
class CleanStopTest {

  private static final Instant NOW = Instant.parse("2026-10-01T06:00:00Z");
  private static final Duration WAIT = Duration.ofSeconds(15);

  @TempDir Path dataDirectory;

  private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
  private final PrintStream errors = new PrintStream(stderr, true, StandardCharsets.UTF_8);

  private static SourceEntry post(String id, String title) {
    return new SourceEntry.Available(
        aSnapshot()
            .sourcePostId(id)
            .title(title)
            .body(title + " is a post about gardens.")
            .publishedAt(Instant.parse("2026-09-0" + id + "T00:00:00Z"))
            .updatedAt(Instant.parse("2026-09-0" + id + "T00:00:00Z"))
            .build());
  }

  private static FakeBlogSource threeNewPosts() {
    FakeBlogSource source = new FakeBlogSource(ChangeOrder.OLDEST_FIRST);
    source.willServe(
        SOUNIE_WP_ID, page(post("1", "Roses"), post("2", "Tulips"), post("3", "Dahlias")));
    return source;
  }

  private Wiring wiring(FakeEmbedder embedder, StopSignal stop) {
    FakeBlogSource wordPress = threeNewPosts();
    Adapters adapters =
        new Adapters(
            Map.of(Platform.WORDPRESS, wordPress, Platform.BLOGGER, wordPress),
            embedder,
            embedder,
            FakeTokenCounter.perWord(1),
            Clock.fixed(NOW, ZoneOffset.UTC));
    return Wiring.assemble(
        dataDirectory, FixedSiteDirectory.of(SOUNIE_WP_DEFINITION), adapters, errors, stop);
  }

  @Test
  @DisplayName(
      "AC-APP-68: closing stdin mid-post saves that post and no other, and the next session"
          + " finishes the rest")
  void a_clean_stop_saves_the_post_in_flight_and_the_next_session_finishes() throws Exception {
    CountDownLatch embedding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean first = new AtomicBoolean(true);
    FakeEmbedder blocking =
        new FakeEmbedder()
            .beforeEachPassageCall(
                passages -> {
                  if (first.getAndSet(false)) {
                    embedding.countDown();
                    awaitQuietly(release);
                  }
                });
    StopRequest stop = new StopRequest();
    Wiring wiring = wiring(blocking, stop);

    try (ExecutorJobTimer timer = new ExecutorJobTimer()) {
      timer.runNowThenEvery(Duration.ofHours(24), wiring.job());
      assertThat(embedding.await(WAIT.toSeconds(), TimeUnit.SECONDS))
          .as("the startup run is embedding post 1")
          .isTrue();
      // The session has ended (INPUT_CLOSED): main runs the shutdown sequence.
      ShutdownSequence sequence =
          new ShutdownSequence(
              stop,
              timer,
              () -> {},
              new ShutdownDrain(new EmbeddingProviderDiscoveryTest.TestProvider(), errors),
              errors);

      CompletableFuture<Void> shutdown =
          CompletableFuture.runAsync(
              sequence::run, command -> Thread.ofPlatform().daemon().start(command));
      Thread.sleep(1000);
      release.countDown();
      shutdown.get(WAIT.toSeconds(), TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }

    assertThat(wiring.getPost().byId("sounie-wp:1")).as("post 1 in the catalog").isPresent();
    assertThat(wiring.getPost().byId("sounie-wp:2")).as("post 2 in the catalog").isEmpty();
    assertThat(wiring.getPost().byId("sounie-wp:3")).as("post 3 in the catalog").isEmpty();
    assertThat(jsonFilesIn(dataDirectory.resolve("catalog/posts/sounie-wp")))
        .as("post files")
        .hasSize(1);
    assertThat(jsonFilesIn(indexDirectory())).as("index files (post 1 only)").hasSize(1);
    assertThat(filesEndingIn(".tmp")).as("temporary files left behind").isEmpty();
    assertThat(stderr.toString(StandardCharsets.UTF_8))
        .as("the job's sync report")
        .contains("sync of sounie-wp STOPPED");

    Wiring nextSession = wiring(new FakeEmbedder(), StopSignal.NEVER);
    nextSession.job().run();

    assertThat(found(nextSession, "gardens"))
        .containsExactlyInAnyOrder("sounie-wp:1", "sounie-wp:2", "sounie-wp:3");
  }

  /** The profile subtree of the index for the site, as {@code WiringTest} finds it. */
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

  private static List<String> found(Wiring wiring, String query) {
    return wiring.searchPosts().search(aQuery(query).build()).matches().stream()
        .map(PostMatch::postId)
        .map(id -> id.external())
        .toList();
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
