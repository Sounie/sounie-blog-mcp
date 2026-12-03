# 16. Confirm unlisted posts before withdrawing them, and follow Blogger's reported total

Date: 2026-12-04

## Status
Accepted (2026-12-04, by the owner; server robustness plan, phase 4; branch `feature/blogger-short-page`).

Owner rulings, 2026-12-04 (catalog.md Q19 to Q23):
- "If we can detect that a post has been withdrawn then we should respect that and remove it from our local index."
  The option chosen was "Confirm unlisted posts", on every full reconcile, `COMPLETED` as well as `PARTIAL`.
- "401 or 403 should be treated as a signal that the post should no longer be searchable." So 401, 403, 404 and 410 on a
  confirmation withdraw the post. Anything else keeps it: 200, a transient failure, any other failure, or a stop.
- The incremental listing is unchanged.
- The bounds are accepted: at most 25 confirmations per site per sync, in ascending post ID order; the first
  unobtainable answer ends the pass; unconfirmed posts are checked again at the next reconcile.
- From 2026-12-02: "Short Blogger page: avoid the edge case where possible", with `SourceUnavailable` (`PARTIAL`) as the
  fallback.

## Context
- Review finding sync 2: `BloggerSource` ends every listing at a page shorter than 150 entries, even when
  `openSearch$totalResults` says more remain. A reconcile then treats the listing as complete and withdraws every stored post
  it didn't see. Those posts are deleted from the catalog, and through `CatalogPostWithdrawn` from the search index.
- Until now, being unlisted by a `COMPLETED` reconcile was enough to withdraw a post. A `PARTIAL` reconcile withdrew
  nothing. So deletions would never be honoured for a source whose listing never completes, for example a feed whose total
  permanently over-reports.
- Offset paging (`start-index`) can also skip a live post in an otherwise complete listing, if posts move while the
  listing is read.
- Phase 3 (ADR 0015) bounds and retries every sync request inside the adapters, under the run's `SyncStop`, and limits a
  sync to 50 pages.
- Neither platform documents what its single-post resource returns for a deleted or unpublished post.

## Decision
1. **A full Blogger listing follows the reported total.** Without `changedSince`, a short page doesn't end the listing
   while the total says more remain: paging continues at `start-index + entries received`. An empty page before the total
   is reached is `SourceUnavailable` (a *stalled listing*). Without a usable total, paging continues until a short or empty
   page, as before. A changes listing (`updated-min`) is unchanged. Owners: `BloggerSource`, `PagingRule.EmptyPageStalls`.
2. **Unlisted posts are withdrawn only when the source confirms them gone, on every reconcile.** After a reconcile
   listing that is `COMPLETED` or `PARTIAL`, and whose withdrawals aren't suppressed, each unlisted post is checked with
   one `GET` of its own resource. 401, 403, 404 or 410 withdraws it (`NO_LONGER_LISTED`), and every other answer keeps
   it. `FAILED` and `STOPPED` runs and incremental syncs make no confirmations. `markReconciled` still follows only a
   `COMPLETED` listing.
3. **The port grows one method.** `BlogSource.presenceOf(Site, SourcePostId, SyncStop)` returns `PostPresence`: `GONE`,
   `PRESENT`, `UNCONFIRMED` or `UNREACHABLE`. It goes through `JsonHttp` with phase 3's limits, retry policy and stop guard.
   `ResponseStatus` gains `GONE` (401, 403, 404, 410), which produces a new final `AttemptOutcome.Gone`. Every outcome
   variant has two readings: `body()` for a listing, where `Gone` throws `SourceUnavailable` exactly as `Permanent` does,
   and `presence()` for a confirmation. The caller picks the reading by calling `JsonHttp.get` or `JsonHttp.presence`, so
   there is no flag (ADR 0004).
4. **The endpoints are used without a documented contract.** Blogger: `GET /feeds/posts/default/<id>?alt=json`.
   WordPress: `GET /wp-json/wp/v2/posts/<id>?_fields=id`. The body isn't read. Our own WireMock tests fix how each answer
   is treated, and an unexpected answer keeps the post.
5. **The work is bounded.** Each confirmation is a unit of work: the stop is checked before each one. At most 25 are made
   per site per sync, in ascending post ID order. The pass ends at the first `UNREACHABLE` answer. Posts left unconfirmed
   are kept, reported in one `UNLISTED_POSTS_NOT_CONFIRMED` warning, and checked at the next reconcile.

## Alternatives considered
- **Confirm only after a `PARTIAL` listing, and let a complete listing withdraw as before.** Rejected: it keeps two
  withdrawal rules, and a complete listing that missed a live post through an offset shift would still withdraw it.
  Confirming every unlisted post costs nothing on a normal reconcile, because no posts are unlisted.
- **Paging fix only, with `PARTIAL` and no withdrawals as the fallback.** Rejected by the owner: deletions would never be
  honoured while a source's listing can't complete.
- **Follow the total on the incremental listing too.** Rejected by the owner: it isn't documented whether the total
  respects `updated-min`, and an incremental listing never withdraws.
- **Treating only 404 and 410 as gone.** Rejected by the owner: a post the public can't read (401, 403) should no longer
  be searchable.
- **A `boolean` or mode parameter on status mapping, for listing versus confirmation.** Rejected (ADR 0004 rule 5): the
  outcome variant answers both readings.
- **No cap, or stopping at any non-`PRESENT` answer.** No cap would let a partial listing of a large site make hundreds of
  requests. Stopping at any unconfirmed answer would let one odd post block every later confirmation. Only an
  unobtainable answer (retries exhausted, or stopped) ends the pass.
- **Parsing the confirmation body.** Rejected as unneeded: the owner's rule is about the HTTP answer.

## Consequences
- A short or empty Blogger page can no longer withdraw live posts. In the worst case a reconcile ends `PARTIAL` and
  withdraws only the posts the source confirms gone.
- Deletions are honoured even when a site's reconcile never completes (an over-reporting total, the page limit), up to
  25 per run. Unpublished posts that the platform answers with 401 or 403 leave the index too.
- A deleted post costs one extra `GET` before it is withdrawn. A failing source costs at most one extra retry chain
  (33 s) per partial reconcile.
- If a platform changes its undocumented answers, posts are kept rather than wrongly withdrawn, and the warning shows it.
- `BlogSource` and its fakes gain `presenceOf`. Tests that expect `NO_LONGER_LISTED` withdrawals script `GONE`.
- `docs/reference/lifecycle.md` sections 5.1, 9 and 10 change in the same PR: confirmation becomes a new unit of work
  (wording drafted in catalog.md 3.9). Threads, exit paths and wait bounds are unchanged.
