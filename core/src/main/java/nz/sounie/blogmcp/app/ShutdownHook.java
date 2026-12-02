package nz.sounie.blogmcp.app;

import java.util.Objects;

/**
 * The JVM shutdown hook (app.md 3.10): reports {@link ExitTrigger#SIGNALLED}, then joins the
 * shutdown sequence. It never waits for {@code main}. On our own {@code System.exit} the session
 * end is already recorded and the sequence already done, so it returns at once.
 */
public final class ShutdownHook implements Runnable {

  private final SessionEnd session;
  private final ShutdownSequence sequence;

  public ShutdownHook(SessionEnd session, ShutdownSequence sequence) {
    this.session = Objects.requireNonNull(session, "session");
    this.sequence = Objects.requireNonNull(sequence, "sequence");
  }

  @Override
  public void run() {
    session.report(ExitTrigger.SIGNALLED);
    sequence.run();
  }
}
