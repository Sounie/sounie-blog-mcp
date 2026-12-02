package nz.sounie.blogmcp.app;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Fake of our {@link ProcessExit} port: records each status instead of exiting. */
final class RecordingProcessExit implements ProcessExit {

  private final List<Integer> statuses = new CopyOnWriteArrayList<>();

  @Override
  public void exit(int status) {
    statuses.add(status);
  }

  List<Integer> statuses() {
    return List.copyOf(statuses);
  }
}
