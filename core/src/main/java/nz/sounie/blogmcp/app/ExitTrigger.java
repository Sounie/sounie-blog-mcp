package nz.sounie.blogmcp.app;

import java.util.function.Consumer;

/**
 * Why the session ended (app.md 3.10, ADR 0012). Each trigger owns its stderr description and its
 * exit status: non-zero means "the client may still be there and should restart me".
 */
public enum ExitTrigger {
  /** Stdin reached end of file. Status 0. */
  INPUT_CLOSED("blog-mcp: stdin closed (end of input); shutting down", exitWith(0)),
  /** The parent process died with stdin still open. Status 0. */
  PARENT_GONE("blog-mcp: the parent process has exited; shutting down", exitWith(0)),
  /** A read from stdin threw an {@code IOException}. Status 74 ({@code EX_IOERR}). */
  INPUT_FAILED("blog-mcp: reading stdin failed; shutting down with status 74", exitWith(74)),
  /**
   * The SDK's session closed without end of file or a read error. Status 76 ({@code EX_PROTOCOL}).
   */
  READER_STOPPED(
      "blog-mcp: the MCP session closed (an unreadable or oversized input line, or another reader"
          + " stop); shutting down with status 76",
      exitWith(76)),
  /** SIGTERM or SIGINT; the JVM is already exiting with its own signal status. */
  SIGNALLED("blog-mcp: signalled to stop; shutting down", exit -> {}),
  /** A fatal JVM error (app.md 3.11, ADR 0013). Status 70 ({@code EX_SOFTWARE}). */
  FATAL_ERROR(
      "blog-mcp: a fatal JVM error (the JVM is broken or out of resources); shutting down with"
          + " status 70 so the client can restart the server",
      exitWith(70));

  private final String description;
  private final Consumer<ProcessExit> leaving;

  ExitTrigger(String description, Consumer<ProcessExit> leaving) {
    this.description = description;
    this.leaving = leaving;
  }

  private static Consumer<ProcessExit> exitWith(int status) {
    return exit -> exit.exit(status);
  }

  /** One stderr line naming the cause. */
  public String description() {
    return description;
  }

  /** Ends the process with this trigger's status, or does nothing for a signal. */
  public void leave(ProcessExit exit) {
    leaving.accept(exit);
  }
}
