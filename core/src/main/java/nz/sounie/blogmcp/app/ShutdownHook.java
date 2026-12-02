package nz.sounie.blogmcp.app;

/**
 * The JVM shutdown hook (app.md 3.10): reports {@link ExitTrigger#SIGNALLED}, then joins the
 * shutdown sequence. It never waits for {@code main}.
 */
public final class ShutdownHook implements Runnable {

  public ShutdownHook(SessionEnd session, ShutdownSequence sequence) {}

  @Override
  public void run() {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
