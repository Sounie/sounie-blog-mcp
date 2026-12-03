package nz.sounie.blogmcp.catalog.adapter.out;

import java.time.Duration;

/** The wait between two request attempts (catalog.md 3.7). Tests record it instead of waiting. */
@FunctionalInterface
interface Pause {

  /**
   * Sleeps for the duration. An interrupt (which the job never sends, ADR 0012) ends the sleep and
   * stays set, so the next attempt ends at once as a permanent failure.
   */
  Pause SLEEP =
      duration -> {
        try {
          Thread.sleep(duration);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      };

  void pause(Duration duration);
}
