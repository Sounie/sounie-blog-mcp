package nz.sounie.blogmcp.search.adapter.out.embedding.gemma2.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import nz.sounie.blogmcp.search.domain.query.QueryPassage;
import nz.sounie.blogmcp.search.domain.text.Passage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;

/**
 * Search priority in {@code gemma2-server} (app.md 3.12, ADR 0014): the embedder serialises through
 * a fair {@code ModelGate}, so a query waiting behind an indexing request is sent before the
 * indexing thread's next request. The gate's fairness itself is tested on {@code ModelGate}
 * (AC-SRCH-86); this is the one wiring test for this provider.
 *
 * <p>Real HTTP through the real LangChain4j client. LM Studio is stood in for by a JDK {@code
 * HttpServer} on the loopback interface, rather than WireMock, because the test must hold the first
 * request open until it has seen the query waiting; a fixed response delay would make the order a
 * race. Runs in {@code check}; no model server is needed.
 */
class Gemma2EmbedderSearchPriorityTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String FIRST_PASSAGE = "first-indexing-passage";
  private static final String SECOND_PASSAGE = "second-indexing-passage";
  private static final String QUERY = "the-waiting-search";

  private final List<String> arrivals = new CopyOnWriteArrayList<>();
  private final CountDownLatch firstRequestArrived = new CountDownLatch(1);
  private final CountDownLatch releaseFirstRequest = new CountDownLatch(1);
  private final List<Throwable> failures = new CopyOnWriteArrayList<>();
  private final ExecutorService serverThreads = Executors.newCachedThreadPool();
  private HttpServer lmStudio;

  @BeforeEach
  void startTheServer() throws IOException {
    lmStudio = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    lmStudio.setExecutor(serverThreads);
    lmStudio.createContext("/v1/embeddings", this::embeddings);
    lmStudio.start();
  }

  @AfterEach
  void stopTheServer() {
    releaseFirstRequest.countDown();
    lmStudio.stop(0);
    serverThreads.shutdownNow();
  }

  /** Records which input arrived, holds the first indexing request, and answers one vector. */
  private void embeddings(HttpExchange exchange) throws IOException {
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String input =
        Stream.of(FIRST_PASSAGE, SECOND_PASSAGE, QUERY)
            .filter(body::contains)
            .findFirst()
            .orElse(body);
    arrivals.add(input);
    if (input.equals(FIRST_PASSAGE)) {
      firstRequestArrived.countDown();
      awaitQuietly(releaseFirstRequest);
    }
    byte[] reply = oneEmbedding().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, reply.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(reply);
    }
  }

  private static String oneEmbedding() {
    String vector =
        IntStream.range(0, 768)
            .mapToObj(i -> i == 0 ? "1.0" : "0.0")
            .collect(Collectors.joining(",", "[", "]"));
    return "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":"
        + vector
        + "}],\"model\":\"text-embedding-embeddinggemma-2\","
        + "\"usage\":{\"prompt_tokens\":1,\"total_tokens\":1}}";
  }

  private Thread start(String name, Runnable body) {
    return Thread.ofPlatform()
        .daemon()
        .name(name)
        .uncaughtExceptionHandler((t, e) -> failures.add(e))
        .start(body);
  }

  @RepeatedTest(5)
  @DisplayName(
      "Search priority: a query waiting behind an indexing request goes before the next one")
  void a_waiting_query_is_sent_before_the_next_indexing_request() throws InterruptedException {
    Gemma2Embedder embedder =
        new Gemma2Embedder(
            "http://"
                + lmStudio.getAddress().getHostString()
                + ":"
                + lmStudio.getAddress().getPort()
                + "/v1",
            BOUND);
    Thread indexing =
        start(
            "indexing",
            () -> {
              embedder.embedPassages(List.of(new Passage(FIRST_PASSAGE)));
              embedder.embedPassages(List.of(new Passage(SECOND_PASSAGE)));
            });
    assertThat(firstRequestArrived.await(BOUND.toSeconds(), TimeUnit.SECONDS))
        .as("the first indexing request reached the server")
        .isTrue();
    Thread query = start("query", () -> embedder.embedQuery(new QueryPassage(QUERY)));
    awaitWaitingInALock(query);

    releaseFirstRequest.countDown();

    assertThat(indexing.join(BOUND)).as("indexing finished").isTrue();
    assertThat(query.join(BOUND)).as("the query finished").isTrue();
    assertThat(failures).as("failures on the calling threads").isEmpty();
    assertThat(arrivals).containsExactly(FIRST_PASSAGE, QUERY, SECOND_PASSAGE);
  }

  /** Polls, for at most 5 s, until the thread is parked inside a {@code ReentrantLock} method. */
  private static void awaitWaitingInALock(Thread thread) throws InterruptedException {
    long deadline = System.nanoTime() + BOUND.toNanos();
    while (!waitingInALock(thread) && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
    assertThat(waitingInALock(thread))
        .as("%s is waiting at the model gate (now %s)", thread.getName(), thread.getState())
        .isTrue();
  }

  private static boolean waitingInALock(Thread thread) {
    return thread.getState() == Thread.State.WAITING
        && Arrays.stream(thread.getStackTrace())
            .anyMatch(frame -> frame.getClassName().startsWith(ReentrantLock.class.getName()));
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(BOUND.toSeconds() * 2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
