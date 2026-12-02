package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * AC-APP-69: only a {@link VirtualMachineError} is fatal, and only a fatal error ends the session
 * (app.md 3.11, ADR 0013). The one place the classification is tested.
 */
class ErrorSeverityTest {

  private final SessionEnd session = new SessionEnd();
  private final List<ExitTrigger> ended = new CopyOnWriteArrayList<>();

  static Stream<Throwable> fatal() {
    return Stream.of(
        new OutOfMemoryError("simulated"),
        new StackOverflowError("simulated"),
        new InternalError("simulated"));
  }

  static Stream<Throwable> contained() {
    return Stream.of(
        new NoClassDefFoundError("x/Y"),
        new UnsatisfiedLinkError("no onnxruntime in java.library.path"),
        new ExceptionInInitializerError("static init failed"),
        new AssertionError("simulated"),
        new IllegalStateException("simulated"),
        new RuntimeException("wraps", new OutOfMemoryError("simulated")));
  }

  @ParameterizedTest
  @MethodSource("fatal")
  @DisplayName("AC-APP-69: a VirtualMachineError is fatal")
  void a_virtual_machine_error_is_fatal(Throwable thrown) {
    assertThat(ErrorSeverity.of(thrown)).isEqualTo(ErrorSeverity.FATAL);
  }

  @ParameterizedTest
  @MethodSource("contained")
  @DisplayName(
      "AC-APP-69: any other Error or RuntimeException is contained, even one caused by a fatal"
          + " error")
  void any_other_throwable_is_contained(Throwable thrown) {
    assertThat(ErrorSeverity.of(thrown)).isEqualTo(ErrorSeverity.CONTAINED);
  }

  @Test
  @DisplayName("AC-APP-69: a fatal error ends the session with FATAL_ERROR")
  void fatal_ends_the_session_with_fatal_error() throws InterruptedException {
    ErrorSeverity.FATAL.escalate(session);

    assertThat(SessionEnds.within(Duration.ofSeconds(5), session))
        .contains(ExitTrigger.FATAL_ERROR);
  }

  @Test
  @DisplayName("AC-APP-69: a contained error leaves the session running")
  void contained_leaves_the_session_running() {
    session.whenEnded(ended::add);

    ErrorSeverity.CONTAINED.escalate(session);

    assertThat(ended).isEmpty();
  }

  @Test
  @DisplayName(
      "AC-APP-69: the escalation leaves the session running for a contained error, then ends it"
          + " for a fatal one")
  void the_escalation_ends_the_session_only_for_a_fatal_error() throws InterruptedException {
    session.whenEnded(ended::add);
    Consumer<Throwable> escalation = ErrorSeverity.escalationTo(session);

    escalation.accept(new UnsatisfiedLinkError("no onnxruntime in java.library.path"));

    assertThat(ended).as("ended by a contained error").isEmpty();
    assertThat(SessionEnds.within(Duration.ofMillis(100), session))
        .as("await still blocks")
        .isEmpty();

    escalation.accept(new OutOfMemoryError("simulated"));

    assertThat(ended).containsExactly(ExitTrigger.FATAL_ERROR);
    assertThat(SessionEnds.within(Duration.ofSeconds(5), session))
        .contains(ExitTrigger.FATAL_ERROR);
  }

  @Test
  @DisplayName("AC-APP-69: a fatal error after the session has ended leaves the first trigger")
  void a_fatal_error_after_the_session_ended_changes_nothing() throws InterruptedException {
    session.report(ExitTrigger.INPUT_CLOSED);

    ErrorSeverity.escalationTo(session).accept(new OutOfMemoryError("simulated"));

    assertThat(SessionEnds.within(Duration.ofSeconds(5), session))
        .contains(ExitTrigger.INPUT_CLOSED);
  }
}
