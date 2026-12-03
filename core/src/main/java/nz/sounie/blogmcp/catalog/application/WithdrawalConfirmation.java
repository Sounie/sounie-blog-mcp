package nz.sounie.blogmcp.catalog.application;

import nz.sounie.blogmcp.catalog.domain.post.PostRepository;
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

  /** What the pass did: posts withdrawn, confirmed present, and kept without confirmation. */
  record Tally(int withdrawn, int confirmedPresent, int notConfirmed) {}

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
    this.cap = cap;
    this.source = source;
    this.posts = posts;
    this.withdrawals = withdrawals;
    this.stop = stop;
  }

  /** Confirms the site's stored posts that {@code listing} doesn't list. */
  Tally confirm(Site site, Listing listing) {
    throw new UnsupportedOperationException("not implemented yet");
  }
}
