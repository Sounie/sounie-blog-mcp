package nz.sounie.blogmcp.app;

/**
 * Ends the session when the process that launched us dies (app.md 3.10): {@code onExit()} on the
 * parent handle taken once at startup reports {@link ExitTrigger#PARENT_GONE}.
 */
public final class ParentWatch {

  private ParentWatch() {}

  /** Reports {@code PARENT_GONE} to the session end once the parent has exited. */
  public static void start(ProcessHandle parent, SessionEnd session) {
    parent.onExit().thenRun(() -> session.report(ExitTrigger.PARENT_GONE));
  }
}
