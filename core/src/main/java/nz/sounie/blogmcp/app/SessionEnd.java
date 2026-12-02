package nz.sounie.blogmcp.app;

/**
 * The moment the MCP session can no longer serve (app.md 3.10). The first exit trigger reported
 * wins; later ones change nothing.
 */
public final class SessionEnd {

  /** Records the trigger if it is the first. */
  public void report(ExitTrigger trigger) {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** Waits for the first report; the winning trigger. */
  public ExitTrigger await() throws InterruptedException {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
