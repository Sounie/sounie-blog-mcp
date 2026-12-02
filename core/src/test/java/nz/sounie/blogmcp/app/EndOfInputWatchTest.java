package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AC-APP-57: end of file and read errors on stdin are reported to the session end, and the reader
 * (the SDK's transport) sees no difference.
 */
class EndOfInputWatchTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final SessionEnd session = new SessionEnd();

  private InputStream watched(InputStream in) {
    return EndOfInputWatch.wrap(in, session).stream();
  }

  private static InputStream abc() {
    return new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("AC-APP-57: read() passes the bytes through and end of file reports INPUT_CLOSED")
  void single_byte_reads_pass_through_and_end_of_file_reports_input_closed()
      throws IOException, InterruptedException {
    InputStream in = watched(abc());
    ByteArrayOutputStream read = new ByteArrayOutputStream();

    for (int b = in.read(); b >= 0; b = in.read()) {
      read.write(b);
    }

    assertThat(read.toString(StandardCharsets.UTF_8)).isEqualTo("abc");
    assertThat(SessionEnds.within(TIMEOUT, session)).contains(ExitTrigger.INPUT_CLOSED);
  }

  @Test
  @DisplayName(
      "AC-APP-57: read(byte[], int, int) passes the bytes through and end of file reports"
          + " INPUT_CLOSED")
  void buffered_reads_pass_through_and_end_of_file_reports_input_closed()
      throws IOException, InterruptedException {
    InputStream in = watched(abc());
    ByteArrayOutputStream read = new ByteArrayOutputStream();
    byte[] buffer = new byte[2];

    for (int n = in.read(buffer, 0, buffer.length); n >= 0; n = in.read(buffer, 0, buffer.length)) {
      read.write(buffer, 0, n);
    }

    assertThat(read.toString(StandardCharsets.UTF_8)).isEqualTo("abc");
    assertThat(SessionEnds.within(TIMEOUT, session)).contains(ExitTrigger.INPUT_CLOSED);
  }

  @Test
  @DisplayName("AC-APP-57: reading input before end of file reports nothing")
  void reading_before_end_of_file_reports_nothing() throws IOException, InterruptedException {
    InputStream in = watched(abc());

    assertThat(in.readNBytes(3)).hasSize(3);

    assertThat(SessionEnds.within(Duration.ofMillis(100), session)).isEmpty();
  }

  @Test
  @DisplayName("AC-APP-57: a read error reaches the reader unchanged and reports INPUT_FAILED")
  void a_read_error_reaches_the_reader_unchanged_and_reports_input_failed()
      throws IOException, InterruptedException {
    IOException boom = new IOException("boom");
    InputStream in = watched(failingOnSecondRead(boom));

    assertThat(in.read()).isEqualTo('a');
    assertThatThrownBy(in::read).isSameAs(boom);

    assertThat(SessionEnds.within(TIMEOUT, session)).contains(ExitTrigger.INPUT_FAILED);
  }

  /** Answers {@code 'a'} once, then throws. */
  private static InputStream failingOnSecondRead(IOException failure) {
    return new InputStream() {
      private boolean answered;

      @Override
      public int read() throws IOException {
        if (answered) {
          throw failure;
        }
        answered = true;
        return 'a';
      }
    };
  }
}
