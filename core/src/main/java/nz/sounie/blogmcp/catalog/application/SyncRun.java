package nz.sounie.blogmcp.catalog.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import nz.sounie.blogmcp.catalog.domain.post.CanonicalUrlNotOnSite;
import nz.sounie.blogmcp.catalog.domain.post.Post;
import nz.sounie.blogmcp.catalog.domain.post.PostId;
import nz.sounie.blogmcp.catalog.domain.post.PostIdentityMismatch;
import nz.sounie.blogmcp.catalog.domain.post.PostRepository;
import nz.sounie.blogmcp.catalog.domain.post.PostSnapshot;
import nz.sounie.blogmcp.catalog.domain.post.Revision;
import nz.sounie.blogmcp.catalog.domain.post.SourcePostId;
import nz.sounie.blogmcp.catalog.domain.post.WithdrawalReason;
import nz.sounie.blogmcp.catalog.domain.site.Site;
import nz.sounie.blogmcp.catalog.domain.sync.PageCursor;
import nz.sounie.blogmcp.catalog.domain.sync.PageLimit;
import nz.sounie.blogmcp.catalog.domain.sync.PageLimitReached;
import nz.sounie.blogmcp.catalog.domain.sync.SourceEntry;
import nz.sounie.blogmcp.catalog.domain.sync.SourcePage;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;
import nz.sounie.blogmcp.catalog.domain.sync.SyncCheckpoint;
import nz.sounie.blogmcp.catalog.domain.sync.SyncCheckpointRepository;
import nz.sounie.blogmcp.shared.event.IntegrationEventPublisher;

/**
 * One sync of one site. Holds the state of the run (counts, skipped entries, the high-water mark)
 * and is used once. Handles one post per save and publishes each event after its save.
 */
final class SyncRun {

  private final Site site;
  private final SyncMode mode;
  private final BlogSource source;
  private final PostRepository posts;
  private final SyncCheckpointRepository checkpoints;
  private final IntegrationEventPublisher events;
  private final PostWithdrawals withdrawals;
  private final WithdrawalConfirmation confirmation;
  private final Clock clock;
  private final SyncStop stop;

  private final SyncCheckpoint checkpoint;
  private final Optional<Instant> checkpointBefore;
  private final Listing listing = new Listing();

  /** The next page to fetch, or the page a stop left part-handled; empty after the last page. */
  private Optional<PageCursor> unhandledPage = Optional.of(PageCursor.first());

  private int pagesFetched;
  private int published;
  private int revised;
  private int unchanged;
  private int withdrawn;
  private final List<SkippedEntry> skipped = new ArrayList<>();
  private final List<SyncWarning> warnings = new ArrayList<>();
  private Optional<Instant> highWaterMark = Optional.empty();

  SyncRun(
      Site site,
      SyncMode mode,
      BlogSource source,
      PostRepository posts,
      SyncCheckpointRepository checkpoints,
      IntegrationEventPublisher events,
      Clock clock,
      SyncStop stop) {
    this.site = site;
    this.mode = mode;
    this.source = source;
    this.posts = posts;
    this.checkpoints = checkpoints;
    this.events = events;
    this.withdrawals = new PostWithdrawals(posts, events);
    this.confirmation =
        new WithdrawalConfirmation(
            WithdrawalConfirmation.PER_SYNC, source, posts, withdrawals, stop);
    this.clock = clock;
    this.stop = stop;
    this.checkpoint = checkpoints.find(site.id()).orElseGet(() -> SyncCheckpoint.start(site.id()));
    this.checkpointBefore = checkpoint.changesSeenUpTo();
  }

  SyncReport run() {
    try {
      fetchPages();
    } catch (SourceUnavailable e) {
      return pagesFetched == 0 ? failed(e.getMessage()) : partial(e.getMessage());
    }
    // A page left unhandled means a stop came first; the PARTIAL rules apply (app.md 3.10).
    return unhandledPage
        .map(page -> report(SyncOutcome.STOPPED, Optional.empty()))
        .orElseGet(this::complete);
  }

  /** No page was handled: nothing to confirm, since every stored post would be unlisted. */
  private SyncReport failed(String error) {
    return report(SyncOutcome.FAILED, Optional.of(error));
  }

  /** Some pages were handled: a reconcile withdraws only unlisted posts confirmed gone (3.9). */
  private SyncReport partial(String error) {
    mode.afterPartialRun(this::withdrawConfirmedUnlistedPosts);
    return report(SyncOutcome.PARTIAL, Optional.of(error));
  }

  private SyncReport complete() {
    source.changeOrder().afterLastPage(this::advanceCheckpoint);
    mode.afterCompleteRun(this::reconcile);
    return report(SyncOutcome.COMPLETED, Optional.empty());
  }

  /**
   * Fetches and handles each page in turn, until none is left, a stop is requested or the page
   * limit is reached ({@link PageLimitReached}, a {@link SourceUnavailable}).
   */
  private void fetchPages() {
    Optional<Instant> changedSince = mode.changedSince(checkpoint);
    Stream.generate(() -> unhandledPage)
        .takeWhile(Optional::isPresent)
        .map(Optional::get)
        .takeWhile(cursor -> !stop.stopRequested())
        .forEach(cursor -> handlePage(fetch(changedSince, cursor)));
  }

  /** One page, within the page limit; the source consults the run's stop while retrying. */
  private SourcePage fetch(Optional<Instant> changedSince, PageCursor cursor) {
    PageLimit.PER_SYNC.beforeFetch(pagesFetched);
    return source.fetch(site, changedSince, cursor, stop);
  }

  /**
   * Handles the page's entries until a stop is requested; the entry in flight always finishes. Only
   * a page whose every entry was handled moves the checkpoint and the cursor on.
   */
  private void handlePage(SourcePage page) {
    pagesFetched++;
    List<SourceEntry> entries = page.entries();
    int handled =
        entries.stream()
            .takeWhile(entry -> !stop.stopRequested())
            .map(this::handled)
            .toList()
            .size();
    if (handled == entries.size()) {
      source.changeOrder().afterPageHandled(this::advanceCheckpoint);
      unhandledPage = page.next();
    }
  }

  // --- entries ---------------------------------------------------------------------------------

  private SourceEntry handled(SourceEntry entry) {
    handle(entry);
    return entry;
  }

  private void handle(SourceEntry entry) {
    listing.record(entry);
    entry.updatedAt().ifPresent(this::noteSourceTimestamp);
    switch (entry) {
      case SourceEntry.Available available -> handleAvailable(available);
      case SourceEntry.NotPublic notPublic -> handleNotPublic(notPublic);
      case SourceEntry.Malformed malformed -> handleMalformed(malformed);
    }
  }

  private void handleAvailable(SourceEntry.Available available) {
    PostSnapshot snapshot = available.snapshot();
    available.notes().forEach(note -> warnSourceNote(snapshot.id().sourcePostId(), note));
    if (takesUrlOfAnotherPost(snapshot)) {
      skipAsDuplicate(snapshot);
    } else {
      apply(snapshot);
    }
  }

  /**
   * Cross-aggregate rule (AC-CAT-17): a canonical URL belongs to at most one post. Only a URL on
   * the site host can be a duplicate; an off-host URL is left for the domain to reject. Checking
   * before applying means a loaded post is never revised and then dropped.
   */
  private boolean takesUrlOfAnotherPost(PostSnapshot snapshot) {
    return snapshot.url().isOn(site)
        && posts
            .findByCanonicalUrl(snapshot.url())
            .filter(holder -> !holder.id().equals(snapshot.id()))
            .isPresent();
  }

  /**
   * Publishes or revises. The domain enforces the site host: an off-host URL is bad source data and
   * is skipped as malformed. {@link PostIdentityMismatch} is an adapter bug, so it propagates.
   */
  private void apply(PostSnapshot snapshot) {
    try {
      posts
          .findById(snapshot.id())
          .ifPresentOrElse(post -> revise(post, snapshot), () -> publish(snapshot));
    } catch (CanonicalUrlNotOnSite e) {
      skip(Optional.of(snapshot.id().sourcePostId()), SkipReason.MALFORMED, e.getMessage());
    }
  }

  private void publish(PostSnapshot snapshot) {
    Post.Published publication = Post.publish(site, snapshot);
    posts.save(publication.post());
    events.publish(IntegrationEvents.from(publication.event()));
    published++;
  }

  private void revise(Post post, PostSnapshot snapshot) {
    switch (post.revise(site, snapshot)) {
      case Revision.Changed changed -> saveRevision(post, changed);
      case Revision.Touched _ -> saveTimestamp(post);
      case Revision.Unchanged _, Revision.Stale _ -> unchanged++;
    }
  }

  private void saveRevision(Post post, Revision.Changed changed) {
    posts.save(post);
    events.publish(IntegrationEvents.from(changed.event()));
    revised++;
  }

  private void saveTimestamp(Post post) {
    posts.save(post);
    unchanged++;
  }

  private void handleNotPublic(SourceEntry.NotPublic notPublic) {
    posts
        .findById(new PostId(site.id(), notPublic.sourcePostId()))
        .ifPresentOrElse(
            post -> withdraw(post, WithdrawalReason.NO_LONGER_PUBLIC),
            () ->
                skip(
                    Optional.of(notPublic.sourcePostId()),
                    SkipReason.NOT_PUBLIC,
                    "the post is not public"));
  }

  private void handleMalformed(SourceEntry.Malformed malformed) {
    skip(malformed.sourcePostId(), SkipReason.MALFORMED, malformed.reason());
  }

  private void skipAsDuplicate(PostSnapshot snapshot) {
    skip(
        Optional.of(snapshot.id().sourcePostId()),
        SkipReason.DUPLICATE_CANONICAL_URL,
        "canonical URL " + snapshot.url().value() + " belongs to another post");
  }

  private void skip(Optional<SourcePostId> sourcePostId, SkipReason reason, String detail) {
    skipped.add(new SkippedEntry(sourcePostId, reason, detail));
  }

  private void withdraw(Post post, WithdrawalReason reason) {
    withdrawals.withdraw(post, reason);
    withdrawn++;
  }

  // --- checkpoint ------------------------------------------------------------------------------

  private void noteSourceTimestamp(Instant updatedAt) {
    highWaterMark =
        Optional.of(highWaterMark.filter(mark -> mark.isAfter(updatedAt)).orElse(updatedAt));
  }

  /** Moves the checkpoint to the high-water mark, and saves it if that moved it forward. */
  private void advanceCheckpoint() {
    highWaterMark.ifPresent(this::advanceCheckpointTo);
  }

  private void advanceCheckpointTo(Instant mark) {
    Optional<Instant> before = checkpoint.changesSeenUpTo();
    checkpoint.advanceTo(mark);
    if (!checkpoint.changesSeenUpTo().equals(before)) {
      checkpoints.save(checkpoint);
    }
  }

  // --- reconcile -------------------------------------------------------------------------------

  /**
   * After a complete reconcile, withdraws the unlisted posts the source confirms gone, unless the
   * listing cannot be trusted, and then marks the site reconciled.
   */
  private void reconcile() {
    afterWithdrawalDecision(this::markReconciled);
  }

  /** After a partial reconcile: the same withdrawals, but the site is not marked reconciled. */
  private void withdrawConfirmedUnlistedPosts() {
    afterWithdrawalDecision(() -> {});
  }

  /** Runs the confirmation pass and then {@code afterwards}, unless withdrawals are suppressed. */
  private void afterWithdrawalDecision(Runnable afterwards) {
    switch (listing.withdrawalDecision()) {
      case WithdrawalDecision.Withdraw _ -> confirmUnlistedPosts(afterwards);
      case WithdrawalDecision.Suppress suppress -> warn(suppress.warning(), suppress.detail());
    }
  }

  private void confirmUnlistedPosts(Runnable afterwards) {
    WithdrawalConfirmation.Tally tally = confirmation.confirm(site, listing);
    withdrawn += tally.withdrawn();
    tally.warning().ifPresent(warnings::add);
    afterwards.run();
  }

  private void markReconciled() {
    checkpoint.markReconciled(clock.instant());
    checkpoints.save(checkpoint);
  }

  private void warnSourceNote(SourcePostId sourcePostId, String note) {
    warnings.add(new SyncWarning(SyncWarning.Kind.SOURCE_NOTE, Optional.of(sourcePostId), note));
  }

  private void warn(SyncWarning.Kind kind, String detail) {
    warnings.add(new SyncWarning(kind, Optional.empty(), detail));
  }

  private SyncReport report(SyncOutcome outcome, Optional<String> error) {
    return new SyncReport(
        site.id(),
        mode,
        outcome,
        pagesFetched,
        published,
        revised,
        unchanged,
        withdrawn,
        skipped,
        warnings,
        error,
        checkpointBefore,
        checkpoint.changesSeenUpTo());
  }
}
