package nz.sounie.blogmcp.shared.job;

import java.util.stream.Stream;

/**
 * Tells long-running work whether a stop has been requested. Work consults it only at unit
 * boundaries, so the unit in flight always finishes (app.md 3.10, ADR 0012).
 */
@FunctionalInterface
public interface StopSignal {

  /** A signal that never asks for a stop. */
  StopSignal NEVER = () -> false;

  /** Whether a stop has been requested. */
  boolean stopRequested();

  /** The units, ending before the next unit once a stop is requested; never inside one. */
  default <T> Stream<T> untilStopped(Stream<T> units) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
