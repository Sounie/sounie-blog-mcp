package nz.sounie.blogmcp.app;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Watches stdin for the transport (app.md 3.10): end of file (Claude has gone away) reports {@link
 * ExitTrigger#INPUT_CLOSED}, and a read error reports {@link ExitTrigger#INPUT_FAILED} and is
 * rethrown unchanged, so the transport sees exactly what it would have seen without the watch.
 */
public final class EndOfInputWatch {

  private final InputStream stream;

  private EndOfInputWatch(InputStream in, SessionEnd session) {
    this.stream = new Watched(in, session);
  }

  /**
   * Watches the stream, reporting {@code INPUT_CLOSED} at end of file and {@code INPUT_FAILED} on a
   * read error (rethrown unchanged); the transport reads it through {@link #stream()}.
   */
  public static EndOfInputWatch wrap(InputStream in, SessionEnd session) {
    return new EndOfInputWatch(in, session);
  }

  /** The watched stream, passing every byte through unchanged. */
  public InputStream stream() {
    return stream;
  }

  /** One read from the underlying stream. */
  @FunctionalInterface
  private interface Read {
    int read() throws IOException;
  }

  /** Passes reads through, and reports the end of file or a read error. */
  private static final class Watched extends FilterInputStream {

    private final SessionEnd session;

    Watched(InputStream in, SessionEnd session) {
      super(in);
      this.session = session;
    }

    @Override
    public int read() throws IOException {
      return watching(super::read);
    }

    /**
     * A zero-length read reads nothing and answers 0, as {@link InputStream} specifies, so it can
     * never be mistaken for end of file (some streams answer -1 to it once their data is used up).
     */
    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, buffer.length);
      return length == 0 ? 0 : watching(() -> super.read(buffer, offset, length));
    }

    private int watching(Read read) throws IOException {
      try {
        return noting(read.read());
      } catch (IOException e) {
        session.report(ExitTrigger.INPUT_FAILED);
        throw e;
      }
    }

    private int noting(int result) {
      if (result < 0) {
        session.report(ExitTrigger.INPUT_CLOSED);
      }
      return result;
    }
  }
}
