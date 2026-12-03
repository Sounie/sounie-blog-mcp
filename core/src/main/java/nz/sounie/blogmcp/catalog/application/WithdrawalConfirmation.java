package nz.sounie.blogmcp.catalog.application;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import nz.sounie.blogmcp.catalog.domain.post.PostId;
import nz.sounie.blogmcp.catalog.domain.post.PostRepository;
import nz.sounie.blogmcp.catalog.domain.post.SourcePostId;
import nz.sounie.blogmcp.catalog.domain.post.WithdrawalReason;
import nz.sounie.blogmcp.catalog.domain.site.Site;

/**
 * The confirmation pass (catalog.md 3.9, ADR 0016): asks the source about each unlisted post, in
 * ascending post ID order and at most {@code cap} of them, and withdraws each one confirmed gone
 * with {@code NO_LONGER_LISTED}. The pass ends early at the first {@code UNREACHABLE} answer or a
 * requested stop.
 */
final class WithdrawalConfirmation {

  /** At most this many confirmations per site per sync. */
  static final int PER_SYNC = 25;

  /**
   * Ascending post ID order within one site: by the source post ID, shorter first, then as text.
   * For the platforms' numeric IDs (without leading zeros) that is numeric order, so {@code 99}
   * comes before {@code 100}; for any other ID it is still a fixed, total order.
   */
  private static final Comparator<PostId> ASCENDING_POST_ID =
      Comparator.comparing(
          PostId::sourcePostId,
          Comparator.comparingInt((SourcePostId id) -> id.value().length())
              .thenComparing(SourcePostId::value));

  /** What the pass did: posts withdrawn, confirmed present, and kept without confirmation. */
  record Tally(int withdrawn, int confirmedPresent, int notConfirmed) {

    /** One {@code UNLISTED_POSTS_NOT_CONFIRMED} warning, if any post was kept unconfirmed. */
    Optional<SyncWarning> warning() {
      return Optional.of(notConfirmed)
          .filter(count -> count > 0)
          .map(
              count ->
                  new SyncWarning(
                      SyncWarning.Kind.UNLISTED_POSTS_NOT_CONFIRMED,
                      Optional.empty(),
                      count
                          + " unlisted post(s) kept without confirmation from the source; "
                          + withdrawn
                          + " withdrawn as gone, "
                          + confirmedPresent
                          + " confirmed present"));
    }
  }

  private final int cap;
  private final BlogSource source;
  private final PostRepository posts;
  private final PostWithdrawals withdrawals;
  private final SyncStop stop;

  /**
   * @param cap at most this many confirmations; at least 1
   * @throws IllegalArgumentException if {@code cap} is below 1
   */
  WithdrawalConfirmation(
      int cap,
      BlogSource source,
      PostRepository posts,
      PostWithdrawals withdrawals,
      SyncStop stop) {
    if (cap < 1) {
      throw new IllegalArgumentException("The confirmation cap must be at least 1: " + cap);
    }
    this.cap = cap;
    this.source = source;
    this.posts = posts;
    this.withdrawals = withdrawals;
    this.stop = stop;
  }

  /** Confirms the site's stored posts that {@code listing} doesn't list. */
  Tally confirm(Site site, Listing listing) {
    List<PostId> unlisted =
        posts.findIdsBySite(site.id()).stream()
            .filter(id -> !listing.lists(id.sourcePostId()))
            .sorted(ASCENDING_POST_ID)
            .toList();
    List<PostPresence> answers =
        unlisted.stream()
            .limit(cap)
            .takeWhile(id -> !stop.stopRequested())
            .map(id -> settled(site, id))
            .takeWhile(presence -> !presence.endsPass())
            .toList();
    int withdrawn = count(answers, PostPresence.GONE);
    int present = count(answers, PostPresence.PRESENT);
    return new Tally(withdrawn, present, unlisted.size() - withdrawn - present);
  }

  /** Asks the source about one post, and withdraws it if the answer is gone. */
  private PostPresence settled(Site site, PostId id) {
    PostPresence presence = source.presenceOf(site, id.sourcePostId(), stop);
    presence.settle(() -> withdraw(id));
    return presence;
  }

  private void withdraw(PostId id) {
    posts
        .findById(id)
        .ifPresent(post -> withdrawals.withdraw(post, WithdrawalReason.NO_LONGER_LISTED));
  }

  private static int count(List<PostPresence> answers, PostPresence answer) {
    return (int) answers.stream().filter(answer::equals).count();
  }
}
