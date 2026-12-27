package nz.sounie.blogmcp.app;

import static nz.sounie.blogmcp.app.ServerProcess.eventually;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AC-APP-59 to 61: every way the session can end ends the process. Each provider module's {@code
 * jarTest} runs these against its jar (ADR 0012). No model is loaded: the data directory is empty
 * and the only site is unreachable, so these also run against the {@code gemma2-server} jar.
 *
 * <p>The jar is spawned directly and written to through its stdin, because a bad line cannot be
 * sent through {@code McpClient}.
 */
@Tag("jar")
class SessionEndJarTest {

  /** Long enough for a cold JVM to start and answer {@code initialize}. */
  private static final Duration STARTUP = Duration.ofSeconds(60);

  private static final String INITIALIZE =
      """
      {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",\
      "capabilities":{},"clientInfo":{"name":"session-end","version":"1"}}}\
      """;

  @TempDir Path dir;

  private Path config() throws IOException {
    return Files.writeString(
        dir.resolve("sites.json"),
        """
        {"sites": [{"id": "sounie-wp", "platform": "WORDPRESS", "baseUrl": "https://localhost:1"}]}
        """);
  }

  /** {@code java <sandbox options> -jar <the distribution jar>}. */
  private static List<String> javaCommand() {
    String jar = System.getProperty("blogmcp.distributionJar");
    assertThat(jar).as("system property blogmcp.distributionJar, set by jarTest").isNotBlank();
    List<String> command = new ArrayList<>();
    command.add(ServerProcess.java());
    command.addAll(ServerProcess.sandboxOptions());
    command.addAll(List.of("-jar", jar));
    return command;
  }

  /**
   * A running server, the named pipe the test writes its stdin through, and the file its stderr
   * goes to. Neither is a {@code Process} pipe: on Unix the JDK closes the parent's ends of those
   * when the child is signalled or exits, which would lose stderr written during shutdown and would
   * also close stdin, so end of input ({@code INPUT_CLOSED}) would end the session instead.
   */
  private record Server(Process process, OutputStream stdin, Path stderrFile)
      implements AutoCloseable {
    String errors() {
      return read(stderrFile);
    }

    @Override
    public void close() throws IOException {
      process.destroyForcibly();
      stdin.close();
    }
  }

  /** Starts the jar, sends {@code initialize} and waits for its answer. Stdin stays open. */
  private Server initialisedServer() throws Exception {
    Path stderrFile = dir.resolve("server-stderr.txt");
    Path stdinPipe = namedPipe(dir.resolve("server-stdin"));
    ProcessBuilder builder =
        new ProcessBuilder(javaCommand())
            .redirectInput(stdinPipe.toFile())
            .redirectError(stderrFile.toFile());
    builder.environment().putAll(ServerProcess.environment(config(), dir.resolve("data")));
    builder.environment().remove("JAVA_TOOL_OPTIONS");
    // Opening either end of a named pipe blocks until the other end is opened too.
    CompletableFuture<OutputStream> writer = openingForWriting(stdinPipe);
    Process process = builder.start();
    List<String> stdout = ServerProcess.collectLines(process.getInputStream());
    Server server = new Server(process, writer.get(10, TimeUnit.SECONDS), stderrFile);
    send(server.stdin(), INITIALIZE + "\n");
    eventually(
        STARTUP,
        "the answer to initialize",
        () -> stdout.stream().anyMatch(line -> line.contains("\"id\":1")));
    return server;
  }

  private static void send(OutputStream stdin, String text) throws IOException {
    stdin.write(text.getBytes(StandardCharsets.UTF_8));
    stdin.flush();
  }

  @Test
  @DisplayName("AC-APP-59: a bad input line ends the process with status 76")
  void a_bad_input_line_ends_the_process_with_status_76() throws Exception {
    try (Server server = initialisedServer()) {
      Process process = server.process();
      send(server.stdin(), "\n");

      assertThat(process.waitFor(20, TimeUnit.SECONDS))
          .as("exited within 20 s with stdin open; stderr:%n%s", server.errors())
          .isTrue();
      assertThat(process.exitValue()).as("exit status; stderr:%n%s", server.errors()).isEqualTo(76);
      eventually(
          Duration.ofSeconds(5),
          "the READER_STOPPED description on stderr",
          () -> server.errors().contains(ExitTrigger.READER_STOPPED.description()));
    }
  }

  @Test
  @DisplayName("AC-APP-60: SIGTERM runs the shutdown sequence and exits with status 143")
  void sigterm_runs_the_shutdown_sequence_and_exits_with_the_signal_status() throws Exception {
    try (Server server = initialisedServer()) {
      Process process = server.process();
      process.destroy(); // SIGTERM on macOS and Linux; stdin stays open

      assertThat(process.waitFor(20, TimeUnit.SECONDS))
          .as("exited within 20 s; stderr:%n%s", server.errors())
          .isTrue();
      assertThat(process.exitValue())
          .as("exit status; stderr:%n%s", server.errors())
          .isEqualTo(143);
      eventually(
          Duration.ofSeconds(5),
          "the SIGNALLED description on stderr, showing the sequence ran",
          () -> server.errors().contains(ExitTrigger.SIGNALLED.description()));
    }
  }

  /**
   * The shell is the server's parent. It starts the server in the background with stdin from a
   * named pipe and stderr to a file, prints the server's PID, then waits. The test holds the named
   * pipe's write end, so stdin stays open after the shell is killed. (The shell's own stdin would
   * not do: the JDK closes a child's stdin pipe once that child has exited.)
   */
  private static final String PARENT_SHELL =
      "err=\"$1\"; in=\"$2\"; shift 2; \"$@\" <\"$in\" >/dev/null 2>\"$err\" & echo $!; wait";

  @Test
  @DisplayName(
      "AC-APP-61: the server exits when its parent process dies, even though stdin stays open")
  void the_server_exits_when_its_parent_dies() throws Exception {
    Path stderrFile = dir.resolve("server-stderr.txt");
    Path stdinPipe = namedPipe(dir.resolve("server-stdin"));
    List<String> args =
        new ArrayList<>(
            List.of("-c", PARENT_SHELL, "sh", stderrFile.toString(), stdinPipe.toString()));
    args.addAll(javaCommand());
    Process parent = ServerProcess.start("sh", args, config(), dir.resolve("data"));
    long serverPid = readPid(parent);
    try (OutputStream stdin = openForWriting(stdinPipe)) {
      send(stdin, INITIALIZE + "\n");
      eventually(
          STARTUP,
          "the server's startup sync on stderr (the parent watch is started before the job)",
          () -> read(stderrFile).contains("sounie-wp"));

      parent.destroyForcibly(); // SIGKILL: the parent cannot pass anything on

      eventually(
          Duration.ofSeconds(15),
          "the server to exit after its parent died",
          () -> !isAlive(serverPid));
      eventually(
          Duration.ofSeconds(5),
          "the PARENT_GONE description in the server's stderr",
          () -> read(stderrFile).contains(ExitTrigger.PARENT_GONE.description()));
    } finally {
      ProcessHandle.of(serverPid).ifPresent(ProcessHandle::destroyForcibly);
      parent.destroyForcibly();
    }
  }

  private static Path namedPipe(Path path) throws Exception {
    Process mkfifo = new ProcessBuilder("mkfifo", path.toString()).start();
    assertThat(mkfifo.waitFor(10, TimeUnit.SECONDS) && mkfifo.exitValue() == 0)
        .as("mkfifo %s", path)
        .isTrue();
    return path;
  }

  /** Opening a named pipe blocks until its reader opens it too; bounded here. */
  private static OutputStream openForWriting(Path namedPipe) throws Exception {
    return openingForWriting(namedPipe).get(10, TimeUnit.SECONDS);
  }

  /** Starts opening the named pipe for writing on a daemon thread. */
  private static CompletableFuture<OutputStream> openingForWriting(Path namedPipe) {
    return inBackground(() -> Files.newOutputStream(namedPipe));
  }

  private static long readPid(Process shell) throws Exception {
    BufferedReader out =
        new BufferedReader(new InputStreamReader(shell.getInputStream(), StandardCharsets.UTF_8));
    String line = withinTenSeconds(out::readLine);
    assertThat(line).as("the server's PID from the parent shell").isNotBlank();
    return Long.parseLong(line.strip());
  }

  private interface Blocking<T> {
    T get() throws IOException;
  }

  private static <T> T withinTenSeconds(Blocking<T> call) throws Exception {
    return inBackground(call).get(10, TimeUnit.SECONDS);
  }

  private static <T> CompletableFuture<T> inBackground(Blocking<T> call) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            return call.get();
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        },
        command -> Thread.ofPlatform().daemon().start(command));
  }

  private static boolean isAlive(long pid) {
    return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
  }

  private static String read(Path file) {
    try {
      return Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8) : "";
    } catch (IOException e) {
      return "";
    }
  }
}
