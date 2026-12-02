package nz.sounie.blogmcp.app;

/**
 * Why the session ended (app.md 3.10, ADR 0012). Each trigger owns its stderr description and its
 * exit status.
 */
public enum ExitTrigger {
  /** Stdin reached end of file. Status 0. */
  INPUT_CLOSED,
  /** The parent process died with stdin still open. Status 0. */
  PARENT_GONE,
  /** A read from stdin threw an {@code IOException}. Status 74. */
  INPUT_FAILED,
  /** The SDK's session closed without end of file or a read error. Status 76. */
  READER_STOPPED,
  /** SIGTERM or SIGINT; the JVM is already exiting with its own signal status. */
  SIGNALLED;

  /** One stderr line naming the cause. */
  public String description() {
    throw new UnsupportedOperationException("not implemented yet");
  }

  /** Ends the process with this trigger's status, or does nothing for a signal. */
  public void leave(ProcessExit exit) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
