package nz.sounie.blogmcp.catalog.application;

import static nz.sounie.blogmcp.catalog.domain.site.TestSites.SOUNIE_WP_ID;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * AC-CAT-42 (quiet refresh logging): a sync report is worth a log line after a refresh only when it
 * published, revised or withdrew a post, or its sync failed. The rule is tested here only; the app
 * applies it as a filter (AC-APP-80).
 */
class SyncReportTest {

  private static SyncReport report(
      SyncOutcome outcome, int published, int revised, int unchanged, int withdrawn) {
    return new SyncReport(
        SOUNIE_WP_ID,
        SyncMode.INCREMENTAL,
        outcome,
        1,
        published,
        revised,
        unchanged,
        withdrawn,
        List.of(),
        List.of(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  static Stream<Arguments> changes() {
    return Stream.of(
        Arguments.of("one published", 1, 0, 0),
        Arguments.of("one revised", 0, 1, 0),
        Arguments.of("one withdrawn", 0, 0, 1));
  }

  @ParameterizedTest(name = "{0}, {index}")
  @MethodSource("changes")
  @DisplayName("AC-CAT-42: a completed report that changed a post is worth a line")
  void a_report_that_changed_a_post_is_changed(
      String change, int published, int revised, int withdrawn) {
    assertThat(report(SyncOutcome.COMPLETED, published, revised, 0, withdrawn).changedOrFailed())
        .isTrue();
  }

  @Test
  @DisplayName("AC-CAT-42: a stopped report that published a post is worth a line (AC-APP-81)")
  void a_stopped_report_that_published_is_changed() {
    assertThat(report(SyncOutcome.STOPPED, 1, 0, 0, 0).changedOrFailed()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = SyncOutcome.class,
      names = {"FAILED", "PARTIAL"})
  @DisplayName("AC-CAT-42: a failed or partial report is worth a line, even with nothing changed")
  void a_failed_report_is_worth_a_line(SyncOutcome outcome) {
    assertThat(report(outcome, 0, 0, 0, 0).changedOrFailed()).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = SyncOutcome.class,
      names = {"COMPLETED", "STOPPED", "SKIPPED"})
  @DisplayName("AC-CAT-42: a report that changed nothing and did not fail is not worth a line")
  void a_report_that_changed_nothing_is_quiet(SyncOutcome outcome) {
    assertThat(report(outcome, 0, 0, 0, 0).changedOrFailed()).isFalse();
  }

  @ParameterizedTest
  @EnumSource(
      value = SyncOutcome.class,
      names = {"COMPLETED", "STOPPED"})
  @DisplayName("AC-CAT-42: unchanged and touched posts (counted as unchanged) are not a change")
  void unchanged_posts_are_not_a_change(SyncOutcome outcome) {
    assertThat(report(outcome, 0, 0, 3, 0).changedOrFailed()).isFalse();
  }
}
