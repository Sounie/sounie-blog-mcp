package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The JVM hook's wiring (app.md 3.10): it reports {@code SIGNALLED} and joins the shutdown
 * sequence. End to end under a real SIGTERM: AC-APP-60 in {@link SessionEndJarTest}.
 */
class ShutdownHookTest {

  @Test
  @DisplayName("AC-APP-60: the shutdown hook reports SIGNALLED and runs the shutdown sequence")
  void the_hook_reports_a_signal_and_runs_the_sequence() throws InterruptedException {
    List<String> steps = new CopyOnWriteArrayList<>();
    PrintStream errors = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    SessionEnd session = new SessionEnd();
    ShutdownSequence sequence =
        new ShutdownSequence(
            new StopRequest(),
            new RecordingJobTimer(),
            () -> steps.add("server closed"),
            new ShutdownDrain(new ShutdownSequenceTest.DrainingProvider(steps), errors),
            errors);

    new ShutdownHook(session, sequence).run();

    assertThat(SessionEnds.within(Duration.ofSeconds(5), session)).contains(ExitTrigger.SIGNALLED);
    assertThat(steps).containsExactly("server closed", "embedder drained PT5S");
  }
}
