package nz.sounie.blogmcp.catalog.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** AC-CAT-58: each answer decides whether the post is withdrawn and whether the pass goes on. */
class PostPresenceTest {

  @Test
  @DisplayName("AC-CAT-58: a post confirmed gone is withdrawn")
  void gone_runs_the_withdrawal() {
    AtomicInteger withdrawals = new AtomicInteger();

    PostPresence.GONE.settle(withdrawals::incrementAndGet);

    assertThat(withdrawals).hasValue(1);
  }

  @ParameterizedTest
  @EnumSource(
      value = PostPresence.class,
      names = {"PRESENT", "UNCONFIRMED", "UNREACHABLE"})
  @DisplayName("AC-CAT-58: a post not confirmed gone is kept")
  void every_other_answer_keeps_the_post(PostPresence presence) {
    AtomicInteger withdrawals = new AtomicInteger();

    presence.settle(withdrawals::incrementAndGet);

    assertThat(withdrawals).hasValue(0);
  }

  @Test
  @DisplayName("AC-CAT-58: an unreachable source ends the confirmation pass")
  void unreachable_ends_the_pass() {
    assertThat(PostPresence.UNREACHABLE.endsPass()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = PostPresence.class,
      names = {"GONE", "PRESENT", "UNCONFIRMED"})
  @DisplayName("AC-CAT-58: an answer that was obtained lets the pass go on")
  void every_other_answer_lets_the_pass_go_on(PostPresence presence) {
    assertThat(presence.endsPass()).isFalse();
  }
}
