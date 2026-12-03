package nz.sounie.blogmcp.catalog.adapter.out;

import java.time.Duration;

/** The wait between two request attempts (catalog.md 3.7). Tests record it instead of waiting. */
@FunctionalInterface
interface Pause {

  /** Sleeps for the duration. */
  Pause SLEEP =
      duration -> {
        throw new UnsupportedOperationException("not implemented yet");
      };

  void pause(Duration duration);
}
