package nz.sounie.blogmcp.app;

/** Port: ends the process with a status. Production: {@code System::exit} (app.md 3.10). */
@FunctionalInterface
public interface ProcessExit {

  void exit(int status);
}
