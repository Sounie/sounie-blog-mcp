package nz.sounie.blogmcp.app.mcp;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import nz.sounie.blogmcp.catalog.adapter.out.InMemoryPostRepository;
import nz.sounie.blogmcp.catalog.application.GetPost;
import nz.sounie.blogmcp.search.adapter.out.FakeEmbedder;
import nz.sounie.blogmcp.search.adapter.out.InMemoryVectorIndex;
import nz.sounie.blogmcp.search.application.SearchPosts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * AC-APP-58: the server reports its session closing, whatever the cause. The real MCP SDK runs on
 * OS pipes (not {@code PipedInputStream}, which fails reads once a writer thread ends); no double
 * of an SDK type.
 */
class BlogMcpServerSessionTest {

  private static final Duration CLOSE_WITHIN = Duration.ofSeconds(5);
  private static final Duration ANSWER_WITHIN = Duration.ofSeconds(10);
  private static final String INITIALIZE =
      """
      {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",\
      "capabilities":{},"clientInfo":{"name":"ac-app-58","version":"1"}}}""";

  private final CountDownLatch sessionClosed = new CountDownLatch(1);
  private final List<String> stdout = new CopyOnWriteArrayList<>();
  private Pipe stdin;
  private Pipe output;
  private OutputStream toServer;
  private BlogMcpServer server;

  private static BlogMcpTools tools() {
    return new BlogMcpTools(
        new SearchPosts(new InMemoryVectorIndex(), new FakeEmbedder()),
        new GetPost(new InMemoryPostRepository()),
        SiteChoices.of(List.of("sounie-wp")),
        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
  }

  @BeforeEach
  void startAndInitialize() throws IOException, InterruptedException {
    stdin = Pipe.open();
    output = Pipe.open();
    toServer = Channels.newOutputStream(stdin.sink());
    collectLines();
    server =
        BlogMcpServer.start(
            Channels.newInputStream(stdin.source()),
            Channels.newOutputStream(output.sink()),
            "test",
            tools(),
            sessionClosed::countDown);

    send(INITIALIZE + "\n");
    awaitAnswer(1);

    assertThat(sessionClosed.getCount()).as("closed before any bad input").isEqualTo(1);
  }

  @AfterEach
  void stop() throws InterruptedException {
    Thread closer =
        Thread.ofPlatform()
            .daemon()
            .start(
                () -> {
                  if (server != null) {
                    server.close();
                  }
                });
    closer.join(Duration.ofSeconds(5));
    closeQuietly(toServer);
    closeQuietly(stdin == null ? null : stdin.source());
    closeQuietly(output == null ? null : output.sink());
    closeQuietly(output == null ? null : output.source());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "not json", "{\"hello\":1}", "[]"})
  @DisplayName("AC-APP-58: an unreadable line closes the session, and the server reports it")
  void an_unreadable_line_is_reported_as_a_session_close(String line)
      throws IOException, InterruptedException {
    send(line + "\n");

    assertThat(sessionClosed.await(CLOSE_WITHIN.toSeconds(), TimeUnit.SECONDS))
        .as("onSessionClosed called within %s after %s", CLOSE_WITHIN, line)
        .isTrue();
  }

  @Test
  @DisplayName("AC-APP-58: a line longer than 16 MB closes the session, and the server reports it")
  void an_oversized_line_is_reported_as_a_session_close() throws InterruptedException {
    byte[] oversized = new byte[16 * 1024 * 1024 + 1024];
    Arrays.fill(oversized, (byte) 'x');
    // On its own thread: once the SDK stops reading, the write blocks until the pipe is closed.
    Thread.ofPlatform()
        .daemon()
        .start(
            () -> {
              try {
                toServer.write(oversized);
                toServer.write('\n');
                toServer.flush();
              } catch (IOException e) {
                // The session closed while the line was being written.
              }
            });

    assertThat(sessionClosed.await(CLOSE_WITHIN.toSeconds(), TimeUnit.SECONDS))
        .as("onSessionClosed called within %s", CLOSE_WITHIN)
        .isTrue();
  }

  @Test
  @DisplayName("AC-APP-58: closing stdin closes the session, and the server reports it")
  void closing_stdin_is_reported_as_a_session_close() throws IOException, InterruptedException {
    toServer.close();

    assertThat(sessionClosed.await(CLOSE_WITHIN.toSeconds(), TimeUnit.SECONDS))
        .as("onSessionClosed called within %s", CLOSE_WITHIN)
        .isTrue();
  }

  private void send(String text) throws IOException {
    toServer.write(text.getBytes(StandardCharsets.UTF_8));
    toServer.flush();
  }

  private void awaitAnswer(int id) throws InterruptedException {
    long deadline = System.nanoTime() + ANSWER_WITHIN.toNanos();
    while (stdout.stream().noneMatch(line -> line.contains("\"id\":" + id))) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("No answer to request " + id + "; stdout: " + stdout);
      }
      Thread.sleep(20);
    }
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
