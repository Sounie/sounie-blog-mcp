package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.json.TypeRef;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import nz.sounie.blogmcp.app.mcp.BlogMcpServer;
import nz.sounie.blogmcp.app.mcp.BlogMcpTools;
import nz.sounie.blogmcp.app.mcp.McpResults;
import nz.sounie.blogmcp.app.mcp.SiteChoices;
import nz.sounie.blogmcp.catalog.adapter.out.InMemoryPostRepository;
import nz.sounie.blogmcp.catalog.application.GetPost;
import nz.sounie.blogmcp.search.adapter.out.InMemoryVectorIndex;
import nz.sounie.blogmcp.search.application.SearchPosts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-73: a call that hits a fatal error ends the session, and any reply it gets is the generic
 * tool error; the reply is best effort, because it races the server's close. The real MCP SDK runs
 * on OS pipes, as in AC-APP-58; the query embedder (our port) throws a simulated {@code
 * OutOfMemoryError}, and a thread does what {@code Main} does: await the session end, then run the
 * shutdown sequence over a fake job timer, the real server close and a fake provider drain.
 */
class FatalToolErrorReplyTest {

  private static final Duration ANSWER_WITHIN = Duration.ofSeconds(10);
  private static final Duration SHUTDOWN_WITHIN = ShutdownSequence.MAX_TOTAL.plusSeconds(5);
  private static final String GENERIC_MESSAGE = "The tool failed unexpectedly";
  private static final String INITIALIZE =
      """
      {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",\
      "capabilities":{},"clientInfo":{"name":"ac-app-73","version":"1"}}}""";
  private static final String INITIALIZED =
      "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
  private static final String SEARCH =
      """
      {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_posts",\
      "arguments":{"query":"gradle"}}}""";

  private final SessionEnd session = new SessionEnd();
  private final List<String> steps = new CopyOnWriteArrayList<>();
  private final List<String> stdout = new CopyOnWriteArrayList<>();
  private final PrintStream errors =
      new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
  private final AtomicReference<BlogMcpServer> server = new AtomicReference<>();
  private Pipe stdin;
  private Pipe output;
  private OutputStream toServer;
  private Thread main;

  private BlogMcpTools toolsWhoseEmbedderRunsOutOfMemory() {
    return new BlogMcpTools(
        new SearchPosts(
            new InMemoryVectorIndex(),
            query -> {
              throw new OutOfMemoryError("simulated");
            }),
        new GetPost(new InMemoryPostRepository()),
        SiteChoices.of(List.of("sounie-wp")),
        errors,
        ErrorSeverity.escalationTo(session));
  }

  @BeforeEach
  void startAndInitialize() throws IOException, InterruptedException {
    stdin = Pipe.open();
    output = Pipe.open();
    toServer = Channels.newOutputStream(stdin.sink());
    collectLines();
    BlogMcpTools tools = toolsWhoseEmbedderRunsOutOfMemory();
    ShutdownSequence sequence =
        new ShutdownSequence(
            new StopRequest(),
            new RecordingJobTimer(),
            () -> {
              server.get().close();
              steps.add("server closed");
            },
            new ShutdownDrain(new ShutdownSequenceTest.DrainingProvider(steps), errors),
            errors);
    server.set(
        BlogMcpServer.start(
            Channels.newInputStream(stdin.source()),
            Channels.newOutputStream(output.sink()),
            "test",
            tools,
            () -> session.report(ExitTrigger.READER_STOPPED)));
    main =
        Thread.ofPlatform()
            .daemon()
            .name("ac-app-73-main")
            .start(
                () -> {
                  try {
                    session.await();
                    sequence.run();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                });

    send(INITIALIZE + "\n");
    assertThat(awaitAnswer(1)).as("answer to initialize").isPresent();
    send(INITIALIZED + "\n");
  }

  @AfterEach
  void stop() throws InterruptedException {
    if (main != null) {
      main.interrupt();
    }
    Thread closer =
        Thread.ofPlatform()
            .daemon()
            .start(() -> Optional.ofNullable(server.get()).ifPresent(BlogMcpServer::close));
    closer.join(Duration.ofSeconds(5));
    closeQuietly(toServer);
    closeQuietly(stdin == null ? null : stdin.source());
    closeQuietly(output == null ? null : output.sink());
    closeQuietly(output == null ? null : output.source());
  }

  @Test
  @DisplayName(
      "AC-APP-73: a call that hits a fatal error ends the session with FATAL_ERROR and closes the"
          + " server; any reply it gets is the generic tool error")
  void a_fatal_error_in_a_call_ends_the_session_and_any_reply_is_the_generic_error()
      throws IOException, InterruptedException {
    send(SEARCH + "\n");

    main.join(SHUTDOWN_WITHIN);

    assertThat(SessionEnds.within(Duration.ofSeconds(5), session))
        .contains(ExitTrigger.FATAL_ERROR);
    assertThat(main.isAlive()).as("the shutdown sequence still running").isFalse();
    assertThat(steps).contains("server closed");
    // The reply races the server's close (ADR 0013), so it is checked only if it got out.
    stdout.stream()
        .filter(line -> line.contains("\"id\":2"))
        .findFirst()
        .map(FatalToolErrorReplyTest::resultOf)
        .ifPresent(
            result -> {
              assertThat(result).containsEntry("isError", true);
              assertThat(result.get("content").toString()).contains(GENERIC_MESSAGE);
            });
  }

  private static Map<String, Object> resultOf(String line) {
    try {
      Map<String, Object> response =
          McpResults.MAPPER.readValue(line, new TypeRef<Map<String, Object>>() {});
      assertThat(response).containsEntry("id", 2).containsKey("result");
      return McpResults.MAPPER.convertValue(
          response.get("result"), new TypeRef<Map<String, Object>>() {});
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void send(String text) throws IOException {
    toServer.write(text.getBytes(StandardCharsets.UTF_8));
    toServer.flush();
  }

  /** The first stdout line answering request {@code id}, or empty if none came in time. */
  private Optional<String> awaitAnswer(int id) throws InterruptedException {
    long deadline = System.nanoTime() + ANSWER_WITHIN.toNanos();
    while (System.nanoTime() < deadline) {
      Optional<String> answer =
          stdout.stream().filter(line -> line.contains("\"id\":" + id)).findFirst();
      if (answer.isPresent()) {
        return answer;
      }
      Thread.sleep(20);
    }
    return Optional.empty();
  }

  private void collectLines() {
    BufferedReader lines =
        new BufferedReader(
            new InputStreamReader(
                Channels.newInputStream(output.source()), StandardCharsets.UTF_8));
    Thread.ofPlatform()
        .daemon()
        .start(
            () -> {
              try (lines) {
                lines.lines().forEach(stdout::add);
              } catch (IOException | UncheckedIOException e) {
                // The pipe was closed at the end of the test.
              }
            });
  }

  private static void closeQuietly(AutoCloseable closeable) {
    if (closeable == null) {
      return;
    }
    try {
      closeable.close();
    } catch (Exception e) {
      // Best effort at the end of a test.
    }
  }
}
