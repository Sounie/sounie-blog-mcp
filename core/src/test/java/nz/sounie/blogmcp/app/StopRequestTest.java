package nz.sounie.blogmcp.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import nz.sounie.blogmcp.catalog.application.SyncStop;
import nz.sounie.blogmcp.search.application.ReconcileStop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** AC-APP-62: a stop request, once made, is seen by both contexts and is never withdrawn. */
class StopRequestTest {

  private final StopRequest stop = new StopRequest();
  private final SyncStop asSync = stop;
  private final ReconcileStop asReconcile = stop;

  /** Both port views, read on a thread other than the caller's. */
  private Boolean[] seenFromAnotherThread() throws Exception {
    return CompletableFuture.supplyAsync(
            () -> new Boolean[] {asSync.stopRequested(), asReconcile.stopRequested()},
            command -> Thread.ofPlatform().daemon().start(command))
        .get(5, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("AC-APP-62: before any request, neither context sees a stop")
  void before_a_request_neither_context_sees_a_stop() {
    assertThat(asSync.stopRequested()).as("as SyncStop").isFalse();
    assertThat(asReconcile.stopRequested()).as("as ReconcileStop").isFalse();
  }

  @Test
  @DisplayName(
      "AC-APP-62: after a request, both contexts see it on another thread, and it stays requested")
  void after_a_request_both_contexts_see_it_on_another_thread_and_it_stays() throws Exception {
    stop.request();

    assertThat(seenFromAnotherThread()).containsExactly(true, true);

    stop.request();

    assertThat(seenFromAnotherThread()).as("after a second request").containsExactly(true, true);
  }
}
