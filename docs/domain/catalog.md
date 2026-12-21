# Catalog bounded context

Status: approved by the owner on 2026-10-01 (decisions recorded in section 8). The post images
additions (ADR 0011 phase 2: section 3.6, AC-CAT-33 to AC-CAT-41, Q9 to Q13) were approved by the
owner on 2026-10-13.
The resilient sync HTTP additions (server robustness phase 3: section 3.7, AC-CAT-43 to AC-CAT-50, Q14 to
Q18, ADR 0015) were approved by the owner on 2026-12-04, with the rulings recorded in section 8.
The short Blogger page additions (server robustness phase 4: sections 3.8 and 3.9, AC-CAT-51 to AC-CAT-59, Q19 to Q23,
ADR 0016) were approved by the owner on 2026-12-04, with the rulings recorded in section 8 (Q19 to Q23).
The compressed sync responses additions (section 3.10, AC-CAT-60 to AC-CAT-66, Q24, ADR 0015 amendment 1) were
approved by the owner on 2026-12-05, with the rulings recorded in section 8 (Q24 and the decisions for 3.10).
Package: `nz.sounie.blogmcp.catalog`
Feature tag for acceptance criteria: `CAT`

## 1. Purpose

The catalog knows **which posts exist** on the configured blogs (any number of WordPress and Blogger sites) and keeps an up-to-date
**local copy** of each one (metadata plus plain-text body). It announces every change to a post's
public content so that other contexts can react to it.

The catalog is responsible for:
- reading the configured sites and validating that configuration;
- syncing each site incrementally from its blog platform, and doing a full reconcile once a day;
- turning platform HTML into plain text, and WordPress tag IDs into tag names (WordPress categories are ignored);
- recording the **post images** inside each post's content (URL, alt text, caption), so that `search` can later embed them (ADR 0011). The catalog never fetches the images themselves;
- answering "give me this post" by post ID or by URL.

It is **not** responsible for:
- chunking, embedding, vector indexing or ranking (the `search` context, slice 2);
- the MCP protocol or tool schemas (the `mcp` adapter, slice 3);
- writing to the blogs. The catalog is read-only towards the platforms.

## 2. Ubiquitous language

| Term | Meaning | Code name |
|---|---|---|
| Site | One configured blog, on any supported platform. It has a site ID, a platform and a base URL. Sites come from configuration, and the catalog never creates them. | `Site` |
| Site ID | User-chosen, stable, lower-case slug that identifies a site (`[a-z0-9-]{1,40}`, e.g. `sounie-wp`). It is part of every post ID, so renaming it re-identifies every post of that site. | `SiteId` |
| Platform | The blogging software behind a site: `WORDPRESS` or `BLOGGER`. In the sites configuration, platform names match case-insensitively (`wordpress`, `WordPress` and `WORDPRESS` are all accepted). | `Platform` |
| Base URL | Absolute `https` URL of the site (scheme, host and optionally a path, but no query or fragment). Its host is the **site host**. | `Site.baseUrl()` |
| Sites configuration | The validated set of all sites, plus the sync interval (slice 3b, owner decision 2026-10-03). It is valid only as a whole (see invariants). It is read from `sites.json`; the file keeps that name. | `SitesConfiguration` |
| Sync interval | (slice 3b, `docs/domain/app.md` 3.8) How long the app waits between the end of one sync-and-reconcile run and the start of the next. It is set by `"syncEveryHours"` in `sites.json`: a whole number, at least 1, default **24** when omitted. It is consumed only by the `app` scheduler. The daily reconcile rule is unchanged, so with 24 hours each run is in practice a reconcile. | `SyncInterval`, `SyncIntervalSetting` (sealed: `Omitted`, `WholeHours`, `Unparseable`), both in `catalog.domain.site` |
| Post | One published blog post as the catalog knows it. It is the aggregate root. | `Post` |
| Source post ID | The platform's own identifier for a post, as a string. WordPress: the numeric `id`. Blogger: the digits after `.post-` in `id.$t`. Never derived from the slug or URL, because those can change. | `SourcePostId` |
| Post ID | The catalog-wide identity of a post: site ID plus source post ID. Its external form is `<siteId>:<sourcePostId>`, e.g. `sounie-wp:123`. | `PostId` |
| Title | Plain-text title. Markup is removed **only where the platform declares the title as HTML**. WordPress `title.rendered` is always HTML, so its tags are stripped and its entities decoded. A Blogger `title.$t` is stripped only when `title.type` is `html` or `xhtml`. When the type is `text` or missing, the title is kept verbatim. So a text title such as `Generics: List<String> & co` is preserved exactly. A title may be empty, but is never null. | `Title` |
| Canonical URL | The public address of the post (WordPress `link`, Blogger `link[rel=alternate]`). It must be absolute `https` on the site host. | `CanonicalUrl` |
| Published at / Updated at | Instants (UTC) at which the platform says the post was first published and last modified. | `publishedAt`, `updatedAt` |
| Tag | Plain-text label attached to a post. Tags are compared case-insensitively and the casing seen first is kept. WordPress **tags** (resolved from their IDs) and Blogger labels become tags. WordPress **categories are ignored entirely**. | `Tag` |
| Body | The post content as plain text, produced from the platform HTML by **text extraction**. | `Body` |
| Body completeness | Whether the body is the `FULL` post text or only a `SUMMARY` (a truncated excerpt from a short feed). | `BodyCompleteness` |
| Text extraction | Turning HTML into plain text: drop `script`/`style`, decode entities, put a paragraph break after block elements, keep whitespace inside `pre`, and collapse other whitespace. | `HtmlToText` port (adapter-implemented) |
| Post image | (phase 2) One image that is part of a post's content. It has a **URL** (absolute `https`, with a host), **alt text** and a **caption**. Alt text and caption are plain text, trimmed, and **empty when absent** (never null), like `Title` and `Body`. An empty `alt=""` and a missing `alt` are therefore the same. | `PostImage` (`catalog.domain.post`) |
| Post images | (phase 2) The ordered list of a post's post images: document order, and **at most one image per URL** (the first occurrence wins, with its alt text and caption). It may be empty. Two lists are equal only with the same images in the same order. | `PostImages` (`catalog.domain.post`) |
| Alt text | The `alt` attribute of an `<img>`, with entities decoded and whitespace collapsed. | `PostImage.altText()` |
| Caption | The text of the `<figcaption>` of the nearest `<figure>` that encloses the `<img>`, extracted like a body and collapsed to one line. Images outside a `<figure>` have an empty caption. | `PostImage.caption()` |
| Image extraction | (phase 2) Reading the post images out of the same content HTML that text extraction reads. It chooses each image's source (see *srcset choice*), resolves it against the post's canonical URL, and drops it if an *image exclusion* applies. Excluded images are dropped silently: they are not skipped entries and raise no sync warning. | `PostImageExtractor` (`catalog.adapter.out`, jsoup) |
| Srcset choice | Which URL an `<img>` contributes: the `srcset` candidate with the **largest width descriptor (`w`) that is at most 2048**. If there is no such candidate, the `src` attribute is used. If neither yields a URL, the `<img>` contributes nothing. | `Srcset` (`catalog.adapter.out`) |
| Image exclusion | One rule that drops an `<img>`: `EMOJI` (class `emoji` or `wp-smiley`); `TOO_SMALL` (a declared `width` or `height` attribute below 64, which also covers 1×1 and 0×0 **tracking pixels**; a value that is not a whole number of pixels, such as `100%`, counts as not declared); `NOT_HTTPS` (the resolved URL is not absolute `https`, which covers `data:` URIs, `http:` URLs and unparseable URLs). Duplicates are not an exclusion rule: `PostImages` owns them. | `ImageExclusion` (enum rule table, `catalog.adapter.out`) |
| Post snapshot | What a blog source currently says about one post, already mapped to catalog language. It is the input to publish and revise. | `PostSnapshot` |
| Source entry | One item returned by a blog source. It is one of: **available** (carries a post snapshot), **not public** (for example a password-protected post) or **malformed** (could not be mapped, with a reason and the source post ID if one could be read). | `SourceEntry` (sealed: `Available`, `NotPublic`, `Malformed`) |
| Blog source | Port that pages through the source entries of a site, optionally only those changed since a given instant. (Phase 4) It also answers withdrawal confirmations. | `BlogSource` (domain port) |
| Source page | One page of source entries, plus whether more pages follow. | `SourcePage` |
| Full listing / changes listing | (server robustness phase 4) What a blog source is asked for. A **full listing** has no `changedSince`: every entry of the site (a reconcile, or the first sync of a site with no checkpoint). A **changes listing** has a `changedSince` (an incremental sync with a checkpoint). Only a full listing in `RECONCILE` mode can lead to withdrawals. | `BlogSource.fetch(…, Optional<Instant> changedSince, …)`: empty or present |
| Page size | How many entries a source asks for per page: Blogger `max-results=150`, WordPress `per_page=100`. | `BloggerSource.MAX_RESULTS`, `WordPressSource.PER_PAGE` |
| Short page / empty page | A page holding fewer entries than the page size / holding none (a Blogger feed with no `entry` key or an empty `entry` array). | `received` in `PagingRule.hasMore(reached, received)` |
| Reported total | How much the platform says the listing holds, read from each response: Blogger `openSearch$totalResults` (entries), WordPress `X-WP-TotalPages` (pages). It is **usable** only if it parses as a whole number (negative counts as 0). Each page is judged by its own response's total. | `PagingRule.from(Optional<String>, int)` → `KnownTotal` or `UntilShortPage` |
| Stalled listing | (phase 4) A Blogger full listing whose page holds no entries while its usable reported total says more remain. The start-index can't advance, so the listing can't be finished: the source is unavailable (`SourceUnavailable`), and the sync ends `PARTIAL` (or `FAILED` on the first page). A `PARTIAL` reconcile withdraws only unlisted posts the source confirms gone (3.9). | `PagingRule.EmptyPageStalls` |
| Unlisted post | (phase 4) A stored post of the site whose source post ID did not appear in a reconcile's listing. On its own, being unlisted never withdraws a post: the source must first confirm it gone. | `Listing.lists(SourcePostId)` is false |
| Withdrawal confirmation | (phase 4, ADR 0016) Asking the source about one unlisted post by its source post ID, with one `GET` of that post's own resource (Blogger: its feed entry; WordPress: its REST post). It is a unit of work: the stop is checked before each one, and phase 3's limits and retry policy apply to its request. | `BlogSource.presenceOf(Site, SourcePostId, SyncStop)` |
| Post presence | (phase 4) The source's answer to a withdrawal confirmation. **`GONE`**: HTTP 401, 403, 404 or 410, so the post is withdrawn (owner, Q22: a post the public can't read should no longer be searchable). **`PRESENT`**: HTTP 200, so it is kept. **`UNCONFIRMED`**: any other permanent answer (another status, or a body over the size limit), so it is kept. **`UNREACHABLE`**: retries exhausted, or a stop prevented an attempt, so it is kept and the confirmation pass ends. | `PostPresence` enum (`catalog.application`) |
| Confirmation pass | (phase 4) After a reconcile's listing is `COMPLETED` or `PARTIAL`, and its withdrawals aren't suppressed: confirm the unlisted posts in ascending post ID order (by source post ID, shorter first, then as text: numeric order for the platforms' IDs), **at most 25 per site per sync**, and withdraw each one confirmed `GONE`. The pass ends early at the first `UNREACHABLE` answer or a requested stop. Every unlisted post it didn't confirm `PRESENT` or `GONE` is kept and counted in one `UNLISTED_POSTS_NOT_CONFIRMED` warning. | `WithdrawalConfirmation` (`catalog.application`), `WithdrawalConfirmation.PER_SYNC` = 25 |
| Request attempt | (server robustness phase 3) One HTTP `GET` to a blog platform and its **whole** response: connecting, any redirects, the headers and the entire body. It is bounded by the attempt timeout and the response size limit. A page fetch is one or more requests (WordPress: the posts listing plus one tag lookup per 100 tag IDs; Blogger: the feed), and each request has up to three attempts. | `JsonHttp` (`catalog.adapter.out`), outcome `AttemptOutcome` |
| Attempt timeout | (phase 3) How long one request attempt may take, from sending to the last byte of the body: **10 s**. On expiry the exchange is cancelled and the attempt is a transient failure. | `HttpLimits.SYNC.attemptTimeout()` |
| Response size limit | (phase 3) At most **16 MiB** of body per response. A larger body is cut off as soon as it passes the limit, never read in full, and the attempt is a permanent failure. (3.10) The same limit applies twice to a compressed response: to the bytes received, and again to the decoded body, which is never inflated past the limit. | `HttpLimits.SYNC.maxBodyBytes()`, `CappedBody`, `ContentCoding` |
| Content coding | (3.10) How a sync response's body is compressed, as its `Content-Encoding` header says. Sync requests offer only **gzip** (`Accept-Encoding: gzip`). **Identity**: no header (or a blank one, or `identity`), so the body is used as received. **Gzip**: `gzip` or `x-gzip` (ignoring case and surrounding spaces), so the body is inflated. Anything else, including `br`, `deflate` and a list of codings such as `gzip, br`, is **unsupported**: a permanent failure. Only a 200 response's body is decoded. | `ContentCoding` (sealed: `Identity`, `Gzip`, `Unsupported`; `catalog.adapter.out`, package-private) |
| Transient failure | (phase 3) An attempt that may succeed if tried again: a transport failure (any `IOException` from the exchange, such as a refused or reset connection, an unknown host, a TLS failure, or the attempt timeout) or HTTP **5xx**. Nothing else is transient. | `AttemptOutcome.Transient`, `ResponseStatus.TRANSIENT` |
| Permanent failure | (phase 3) An attempt that trying again at once won't fix: any status other than 200 that is not 5xx, including **408 and 429** (owner: retrying when rate limited is not sensible, given how time-sensitive processing is), or a body over the response size limit. (3.10) Also a 200 response with an unsupported content coding, a corrupt gzip body, or a body that inflates past the size limit. It is never retried. Unreadable or wrongly shaped JSON in a 200 response is not retried either. | `AttemptOutcome.Permanent`, `ResponseStatus.PERMANENT` |
| Retry policy | (phase 3) At most **3 attempts** per request. After a transient failure it pauses, then tries again: **1 s**, then **2 s** (doubling, capped at 4 s). The first success or permanent failure ends it. When all three attempts fail transiently, the source is unavailable "after 3 attempts". **No pause and no attempt starts once the sync stop is requested**: the request then fails at once as unavailable ("not retried: stop requested"). Only `GET`s are ever sent, so every retry is idempotent. | `RetryPolicy.SYNC`, `AttemptOutcome.Stopped` |
| Pause | (phase 3) The wait between two attempts. In production it sleeps; tests record it instead of waiting. | `Pause` (`catalog.adapter.out`, package-private) |
| Page limit | (phase 3) At most **50 pages** per site per sync. If a source still has a next page after 50, the sync has **reached the page limit**: it ends `PARTIAL`, never `COMPLETED`, so a reconcile isn't marked done. (Phase 4) Unlisted posts are then withdrawn only if the confirmation pass confirms them gone. | `PageLimit.PER_SYNC`, `PageLimitReached` (a `SourceUnavailable`), both in `catalog.domain.sync` |
| Change order | The order in which a blog source returns changed entries: `OLDEST_FIRST`, `NEWEST_FIRST` or `UNORDERED`. It decides when the checkpoint may advance. WordPress is `OLDEST_FIRST` and Blogger is `NEWEST_FIRST` (both verified). | `ChangeOrder` |
| Publish (a post) | Add a post the catalog has not seen before. | `Post.publish(...)` |
| Revise (a post) | Apply a snapshot to a known post, checked against the post's site exactly like publish. A revision is **material** only if the title, body, body completeness, tags, canonical URL, published-at or post images changed. | `Revision Post.revise(Site site, PostSnapshot snapshot)` |
| Withdraw (a post) | Remove a post from the catalog because it is no longer publicly listed. | `Post.withdraw(reason)` |
| Withdrawal reason | `NO_LONGER_LISTED` (missing from a reconcile's listing and, from phase 4, confirmed `GONE` by the source), `NO_LONGER_PUBLIC` (seen as not public, e.g. password-protected) or `SITE_REMOVED` (its site is no longer in the sites configuration; AC-CAT-32). | `WithdrawalReason` |
| Sync | One run that brings a site's posts up to date with its blog source. A sync is either **incremental** (from the checkpoint) or a **reconcile**. | `SyncSite` use case |
| Checkpoint | Per-site high-water mark: the latest `updatedAt` up to which every changed entry is known to have been handled. It is absent before the first successful sync. | `SyncCheckpoint` aggregate |
| Overlap margin | How far before the checkpoint an incremental sync starts asking for changes, to tolerate equal timestamps and paging shifts. It is fixed at **1 hour** (owner decision, Q4). It does **not** need to cover site timezone offsets, because sources always send an explicit UTC offset (see 3.4). | `OverlapMargin` |
| Reconcile | A full pass over every entry of a site, ignoring the checkpoint. It applies all snapshots and then withdraws posts that were not listed (from phase 4, only those the source confirms gone, 3.9). A reconcile is **due** only when the last one is *strictly* older than 24 hours, or there has never been one. `SyncAllSites.run(RECONCILE)` forces a reconcile of every site, whether due or not. | `SyncSite` in `RECONCILE` mode |
| Sync report | Outcome of one sync: mode, outcome, pages fetched, counts of published, revised, unchanged and withdrawn posts, skipped entries with their reasons, warnings, and the checkpoint before and after. `Touched` and `Stale` revisions count as **unchanged**. A stored post that is seen as not public counts as **withdrawn**. | `SyncReport` |
| Sync warning | Something the owner should know about that did not stop an entry being applied. Kinds: `SOURCE_NOTE` (a source-side oddity, e.g. an unresolvable WordPress tag ID); `EMPTY_LISTING_WITHDRAWALS_SUPPRESSED` (a complete or, from phase 4, partial reconcile listed zero entries, so nothing was withdrawn or confirmed); `UNIDENTIFIED_MALFORMED_ENTRY_WITHDRAWALS_SUPPRESSED` (a reconcile met a malformed entry with no readable source post ID, so nothing was withdrawn); (phase 4) `UNLISTED_POSTS_NOT_CONFIRMED` (the confirmation pass kept unlisted posts it couldn't confirm present or gone, because of the 25 cap, an `UNCONFIRMED` or `UNREACHABLE` answer, or a stop; the detail gives the counts). | `SyncWarning` (with `SyncWarning.Kind`) |
| Sync outcome | `COMPLETED` (every page was handled), `PARTIAL` (failed after at least one page was handled, including (phase 3) reaching the page limit), `FAILED` (no page was handled), `SKIPPED` (a sync for the same site was already running) or `STOPPED` (server robustness phase 1: the **sync stop** ended the sync at a unit boundary before every page was handled; app.md 3.10). A stopped sync follows the `PARTIAL` rules: the checkpoint moves only after fully handled pages of an oldest-first source, `afterLastPage` never runs, and in `RECONCILE` mode nothing is withdrawn and `markReconciled` does not happen (AC-APP-63). (Phase 4) A stopped sync makes no withdrawal confirmations either. A `PARTIAL` reconcile runs the confirmation pass, and a `FAILED` one doesn't (3.9). | `SyncOutcome` |
| Sync stop | (server robustness phase 1) Our port that says whether a stop has been requested. `SyncAllSites.run(mode, stop)` passes it through `SyncSite` to `SyncRun`. It is consulted only between units: before each page fetch, before each entry of a page, before each withdrawal of a removed site's posts, and (phase 4) before each withdrawal confirmation. (Phase 3) Inside a page fetch, `SyncRun` passes it to the blog source, which consults it before every request attempt and every pause between attempts (3.7). The entry in flight, including its save, its event and the indexing that event triggers, always finishes. `NEVER` never stops. The app's `StopRequest` implements it, and so does (phase 6) the app's refresh timebox (app.md 3.10, 3.12). | `SyncStop` (`catalog.application`): `stopRequested()`, `NEVER` |
| Refresh sync | (server robustness phase 6) A sync of every configured site in `INCREMENTAL` mode, **never upgraded** to `RECONCILE`, even for a site whose reconcile is due (or that has no checkpoint, which then gets a full listing but no withdrawals and no `markReconciled`). Otherwise exactly like `run`: removed sites' posts are withdrawn first, each site is isolated, and every site gets a report. The app runs it for a search-triggered refresh, under a timebox (app.md 3.12), and logs only the reports that **changed or failed**. | `SyncAllSites.refresh(SyncStop)` |
| Changed or failed (a sync report) | (phase 6) Whether a sync report is worth a log line after a refresh: it published, revised or withdrew at least one post, or its outcome is `FAILED` or `PARTIAL`. `COMPLETED`, `STOPPED` or `SKIPPED` with nothing published, revised or withdrawn is not (unchanged and touched posts don't count). | `SyncReport.changedOrFailed()` |
| Skipped entry | A source entry that was not applied, with its source post ID (if readable) and reason: `MALFORMED`, `NOT_PUBLIC` or `DUPLICATE_CANONICAL_URL`. An unresolvable WordPress tag ID is *not* a skip; it is a `SyncWarning` of kind `SOURCE_NOTE` (AC-CAT-8). | `SkippedEntry` |
| Get post | Look up one post by post ID or by URL. | `GetPost` use case |
| Post reference | (slice 3, `docs/domain/app.md` 3.7) The free text given to `get_post`. It is a **URL** if the trimmed text starts with a scheme and `://`, and a **post ID** otherwise. A reference of either form that does not parse is `InvalidPostReference`. | `PostReference` (sealed `ById`, `ByUrl`), `GetPost.byReference(String)` |
| Post file / checkpoint file | (slice 3) The persisted form of one post or one checkpoint: one JSON file each under the data directory, written atomically. An unreadable file is quarantined, and the startup sync becomes a reconcile (`docs/domain/app.md` 3.3). From phase 2, post files are written as format 2 (they carry post images). Format 1 files are still read, as posts with no images known. They are not quarantined, and the next sync that sees such a post records its images (Q9). | `FilePostRepository`, `FileSyncCheckpointRepository` (`adapter.out`) |

## 3. Aggregates

### 3.1 `Post` (aggregate root)

State: `PostId id`, `CanonicalUrl url`, `Title title`, `Body body`, `BodyCompleteness completeness`,
`Set<Tag> tags`, `PostImages images` (phase 2), `Instant publishedAt`, `Instant updatedAt`.

Behaviour:
- `static Published Post.publish(Site site, PostSnapshot s)` creates the post and returns it with a `PostPublished` event.
- `Revision revise(Site site, PostSnapshot snapshot)` first enforces invariants 1 and 2, exactly like `publish`: it throws `PostIdentityMismatch` if the snapshot is for another post, and `CanonicalUrlNotOnSite` if the URL is not https on `site`'s host. It then returns one of:
  - `Revision.Changed(PostRevised event)` when the snapshot is not older and something material changed;
  - `Revision.Touched` when only `updatedAt` moved forward (the new `updatedAt` is recorded, and no event is raised);
  - `Revision.Unchanged` when nothing changed;
  - `Revision.Stale` when the snapshot's `updatedAt` is older than the stored one (it is ignored).
- `PostWithdrawn withdraw(WithdrawalReason reason)`. The post is then deleted from the repository. No tombstone is kept, so a post that comes back is published again (AC-CAT-24).

Invariants:
1. **Identity**: `PostId` = (`SiteId`, `SourcePostId`). It is assigned once and never changes. A snapshot whose ID belongs to a different post is rejected by `revise` (`PostIdentityMismatch`).
2. **Canonical URL**: absolute, scheme `https`, and host equal (ignoring case) to the site host. This is checked by both `publish` and `revise`. Otherwise the snapshot is invalid (`CanonicalUrlNotOnSite`) and the entry is skipped as malformed. An `http` link is **never** upgraded to `https`; it makes the entry malformed (owner decision, Q7; AC-CAT-16).
3. **Timestamps**: `updatedAt` is never earlier than `publishedAt`. If a source reports `updated < published`, the snapshot normalises `updatedAt := publishedAt`. A post's `updatedAt` **never moves backwards**: a stale snapshot is ignored (`Revision.Stale`).
4. **Material change**: `PostRevised` is raised only when at least one of title, body, completeness, tag set (compared without regard to order or case), canonical URL, published-at or post images (compared as an ordered list, including alt text and caption) differs. A snapshot with the *same* `updatedAt` but different content (for example after a short feed was switched to full) is still applied.
5. **Tags**: trimmed, not blank, de-duplicated without regard to case. An empty set is allowed.
6. **Body**: never null, and may be empty.
7. **Post images** (phase 2): never null, and may be empty. Every image URL is absolute `https` with a host, and no URL appears twice. These are enforced by the value objects (3.6), so `Post` never re-checks them. Image URLs need **not** be on the site host (images are often on a media CDN).

Cross-aggregate rule, checked by the `SyncSite` use case against the repository rather than by `Post`:
- **A canonical URL belongs to at most one post.** If an available entry has a canonical URL that a *different* post already holds, the entry is skipped with reason `DUPLICATE_CANONICAL_URL` and reported.

### 3.2 `SyncCheckpoint` (aggregate root, one per site)

State: `SiteId siteId`, `Optional<Instant> changesSeenUpTo`, `Optional<Instant> lastReconciledAt`.

Behaviour and invariants:
1. `advanceTo(Instant t)` moves `changesSeenUpTo` forward only. A value earlier than or equal to the current one is a no-op, so the checkpoint **never moves backwards**.
2. The checkpoint uses **source timestamps** (the platform's `updatedAt` values), never the local clock. This makes it immune to skew between the local clock and the server clock.
3. `changesSinceForNextSync(OverlapMargin m)` returns `changesSeenUpTo - m`, or empty (meaning a full fetch) when there is no checkpoint yet. The margin is 1 hour (owner decision, Q4).
4. **When it advances** (enforced by `SyncSite`, using the source's `ChangeOrder`):
   - `OLDEST_FIRST`: after a page has been fully handled (every entry applied, skipped or reported, and every changed post saved), the checkpoint advances to the greatest `updatedAt` on that page and is saved. A failure on a later page leaves it at the last fully handled page.
   - `NEWEST_FIRST` or `UNORDERED`: the checkpoint advances only once, after the **last** page, to the greatest `updatedAt` seen in the run. A failure leaves it unchanged. Posts already saved stay saved, and seeing them again later causes no event.
   - Malformed and not-public entries with a readable `updatedAt` count towards the high-water mark, so one permanently bad entry cannot pin the checkpoint. A daily reconcile retries them.
5. `markReconciled(Instant now)` sets `lastReconciledAt`. It is only called after a reconcile with outcome `COMPLETED`. A reconcile is due when `lastReconciledAt` is empty or *strictly* older than 24 hours (exactly 24 hours is not yet due). This uses the local clock, which is acceptable for scheduling. A reconcile that withdrew nothing because of a suppression warning does not call `markReconciled`, so it is retried on the next run.

### 3.3 `Site` and `SitesConfiguration` (reference data, not aggregates)

`Site(SiteId id, Platform platform, URI baseUrl)` is an immutable value that the catalog reads but never
changes. `SitesConfiguration` validates the whole list and reports **all** violations together in
one `InvalidSitesConfiguration` exception:
- (slice 3b; `docs/domain/app.md` 3.8, AC-APP-8 and 10) an optional top-level `syncEveryHours`, which must be a whole JSON
  number of at least 1 if present (default 24 hours). A value below 1, or one that is not a whole number (`"24"`, `24.5`, `true`,
  `null`), is a violation reported with the others;
- at least one site. An empty list is invalid, and a **missing** configuration file is a startup error (`SitesConfigurationMissing`, raised by the `SiteDirectory` adapter) naming the path it looked at (owner decision, Q6; AC-CAT-25);
- site IDs unique and matching `[a-z0-9-]{1,40}`;
- platform is one of the supported values, matched case-insensitively (an unknown string such as `"ghost"` is a violation, not a crash);
- base URL absolute, `https`, with a host, and with no query or fragment;
- no two sites with the same base URL.

Loading the file from `~/.config/blog-mcp/sites.json` (or `BLOG_MCP_CONFIG`) is an adapter concern
behind the domain port `SiteDirectory`.

### 3.4 Ports (in `catalog.domain`)

- `BlogSource`: `ChangeOrder changeOrder()`, `SourcePage fetch(Site site, Optional<Instant> changedSince, PageCursor cursor, SyncStop stop)` (the `stop` parameter is new in phase 3). It throws `SourceUnavailable` on transport or HTTP failure. Adapters choose by `Platform`.
  Contract for every implementation: `changedSince` is an `Instant` and must be sent to the platform **with an explicit UTC offset** (`Z` or `+00:00`), never as a zone-less local date-time. Zone-less values are interpreted in the site's local time by WordPress (AC-CAT-5).
  **No false completeness**: a source must never report a page as the last one when the listing may be truncated.
  - A response whose body has an unexpected shape (not the expected JSON object or array, or a missing entries container where one is required) is `SourceUnavailable`, never an empty page.
  - A missing or unparseable total count (`X-WP-TotalPages`, `openSearch$totalResults`) means "keep paging until a short or empty page", never "no more pages".
  - (Phase 4, 3.8) On a Blogger **full listing** with a usable reported total, a short page does **not** end the listing while the total says more remain: paging continues from the next start-index. An empty page before the total is reached is a **stalled listing**, `SourceUnavailable`, never the last page.
  - Why: a reconcile that wrongly believes it saw the complete listing would withdraw every post it did not see.
  **Bounded and retried** (phase 3, 3.7): the signature becomes `fetch(Site site, Optional<Instant> changedSince,
  PageCursor cursor, SyncStop stop)`. Every request a source makes is bounded in time (attempt timeout) and size
  (response size limit). A transient failure is retried inside the adapter under the retry policy, but no attempt or pause
  starts once `stop` reports a stop. `fetch` throws `SourceUnavailable` only once retrying is over or has been stopped, so
  callers never retry.
  **Withdrawal confirmation** (phase 4, 3.9, ADR 0016): `PostPresence presenceOf(Site site, SourcePostId id, SyncStop stop)`
  sends one `GET` for that post's own resource, under the same limits, retry policy and stop as `fetch`. It never throws
  for an HTTP or transport failure: it returns `GONE` for 401, 403, 404 or 410, `PRESENT` for 200, `UNCONFIRMED` for any other
  permanent answer, and `UNREACHABLE` once retries are exhausted or a stop prevented an attempt. It doesn't parse the body.
- `PostRepository`: `findById(PostId)`, `findByCanonicalUrl(CanonicalUrl)`, `findIdsBySite(SiteId)`, `findSiteIds()`, `save(Post)`, `delete(PostId)`.
- `SyncCheckpointRepository`: `find(SiteId)`, `save(SyncCheckpoint)`, `delete(SiteId)`.
- `SiteDirectory`: `SitesConfiguration load()`.
- `HtmlToText`: `String extract(String html)` and `String decodeEntities(String text)`. jsoup implements it in `adapter.out`. Each `BlogSource` adapter uses it while building `PostSnapshot`s, so the domain only ever sees plain text.

### 3.5 Application use cases (`catalog.application`)

- `SyncSite(siteId, mode = INCREMENTAL | RECONCILE)` returns a `SyncReport`. For each entry it loads, publishes or revises, and saves **one post at a time** (one aggregate per transaction). It then advances and saves the checkpoint according to 3.2. A reconcile withdraws only if the run `COMPLETED` (see AC-CAT-21 to AC-CAT-23). (Phase 4, 3.9) A reconcile whose listing is `COMPLETED` or `PARTIAL` withdraws only the unlisted posts that the confirmation pass confirms `GONE`. `markReconciled` still follows only a `COMPLETED` run. At most one sync runs per site at any moment, and a second request returns `SKIPPED`. (Phase 3) A sync fetches at most the page limit, 50 pages; a source with more ends the sync `PARTIAL` (3.7, AC-CAT-49).
- `SyncAllSites(mode)` runs `SyncSite` for each configured site independently. A failure in one site does not stop the others. `run(INCREMENTAL)` uses `RECONCILE` only for a site whose reconcile is due. `run(RECONCILE)` forces a reconcile of every site. Before syncing, it withdraws every stored post whose site ID is not in the (valid) sites configuration, with reason `SITE_REMOVED`, and deletes that site's checkpoint (owner decision, Q5; AC-CAT-32).
- (phase 6) `SyncAllSites.refresh(stop)` is the **refresh sync**: the same as `run`, except that each site's mode is always `INCREMENTAL`. Which per-site mode applies is a strategy chosen once per entry point (`run`: the requested mode, upgraded when due; `refresh`: `INCREMENTAL`), so the shared loop has no flag (AC-CAT-42). `SyncReport.changedOrFailed()` decides which of its reports the app logs (owner ruling: refreshes log quietly). Whether an outcome counts as a failure is owned by the `SyncOutcome` variant, so the report's rule has no outcome switch.
- `GetPost(PostId | url)` returns `Optional<PostView>`. URL lookup **normalises**: lower-case scheme and host, `http` is treated as `https`, the fragment is dropped, the default port is dropped, and a trailing slash on the path is ignored. The query string is kept.
- Scheduling (run at startup in the background, then every 6 hours) lives in an inbound adapter.

### 3.6 Post images (phase 2, ADR 0011)

Each decision has one owning type, tested there; callers compose them without branching.

| Decision | Owner | Rule |
|---|---|---|
| What a valid post image is | `PostImage(URI url, String altText, String caption)`, a record in `catalog.domain.post` | The compact constructor requires an absolute `https` URL with a host (otherwise `IllegalArgumentException`: the adapter has already excluded such images, so this is a broken invariant, not an expected outcome). Alt text and caption must not be null, and are stripped. Empty means "none". |
| Order and duplicates | `PostImages`, a first-class list in `catalog.domain.post` | `PostImages.of(List<PostImage>)` keeps the given (document) order and drops any later image whose URL equals an earlier one (`URI` equality). `PostImages.none()` is the empty list. |
| Whether images changed | `RevisedAspect.IMAGES` (reads `PostContent::images`) | List equality, so adding, removing or reordering images, or changing an alt text or caption, is a change. No new branching in `Post`. |
| Which URL an `<img>` contributes | `Srcset` (`catalog.adapter.out`, package-private) | Parses `srcset` into candidates and returns the largest `w` descriptor at most 2048 (the first on a tie). Candidates with `x` descriptors, no descriptor, or an unparseable one are ignored. Empty when none qualify, and the caller falls back to `src` with `Optional.or`. |
| Where a relative URL points | `ImageCandidate` (`catalog.adapter.out`, package-private), the attributes of one `<img>` | Resolves the chosen URL against the post's **canonical URL** with standard URI resolution. So a protocol-relative `//host/a.jpg` becomes `https://host/a.jpg`, and `/a.jpg` becomes `https://<site host>/a.jpg`. An absolute `http:` URL stays `http:` (never upgraded, as for canonical URLs, Q7). |
| Whether an `<img>` is excluded | `ImageExclusion` enum (`EMOJI`, `TOO_SMALL`, `NOT_HTTPS`), each constant with `boolean excludes(ImageCandidate)` | A rule table: an image is kept only when no rule excludes it. Each rule is tested alone, plus one test of the composition. |
| Which bodies yield images | `BloggerEntryMapper.BodyText` (the existing body strategy) | A `FULL` body (`content.$t`) is extracted. A `SUMMARY` body (`summary.$t`) yields `PostImages.none()`, because a summary is a truncated excerpt and search excludes summary posts anyway. WordPress bodies are always `FULL` (`content.rendered`). |

`PostImageExtractor` is a concrete jsoup class in `catalog.adapter.out` next to `JsoupHtmlToText`, with
`PostImages extract(String html, CanonicalUrl postUrl)`. It is not a domain or application port: only the
two mappers use it, on the same HTML they pass to `HtmlToText`. It is a pipeline (select `img`, read an
`ImageCandidate`, filter by the rule table, map to `PostImage`, collect into `PostImages`) with no nested
branching. Tests use real jsoup.

Images flow unchanged through every layer: `PostSnapshot.images` → `PostContent.images` → `Post.images`
→ `PostPublished` / `PostRevised` → `IntegrationEvents` → `CatalogPostPublished` / `CatalogPostRevised`,
`ListCatalogPosts` → `CatalogPostState`, and `PostFile` (written as format 2, with an `images`
array of `{url, altText, caption}` objects; format 1 is still read, with no images, per Q9). `Post.restore` takes the images too. `PostView` (`get_post`) does
**not** show images in this phase (Q12).

### 3.7 Resilient sync HTTP (server robustness phase 3, ADR 0015; approved 2026-12-04)

Review findings sync 1, 4 and 5. Owner ruling (2026-12-02): "Consider timeouts and retrying rather than a single
potentially slow attempt impacting the sync."

**Problem today.** `JsonHttp` calls `HttpClient.send(…, ofString)` once. Its 30 s request timeout ends when the headers
arrive (plan, phase 3), so a source that trickles its body, or sends an endless one, holds the single
`sync-and-reconcile` thread indefinitely and buffers the whole body. One slow or reset connection fails the site at
once. A source that always reports another page is followed for ever.

**Shape of the fix.** Retrying, the time bound and the size bound all live **inside the HTTP adapter** (`JsonHttp`),
per request. The one port change is that `BlogSource.fetch` gains a `SyncStop stop` parameter (Q14). `SyncRun` passes its
own stop, so the app's `StopRequest` at shutdown and a refresh's `RefreshTimebox` both reach the retry loop with no new
wiring. `SyncRun`'s outcome rules and the app's wiring don't change: `BlogSources.overHttp()` and the public source
constructors keep their signatures and get the production limits. Test fakes of `BlogSource` take the extra parameter.
The page limit is the only change in the application layer, because it is about a sync run, not about HTTP.

Each decision has one owning type, tested there; callers compose them without branching.

| Decision | Owner | Rule |
|---|---|---|
| How long one attempt may take | `JsonHttp`'s attempt, with `HttpLimits(Duration attemptTimeout, int maxBodyBytes)` (record, `catalog.adapter.out`, package-private; `HttpLimits.SYNC` = 10 s, 16 MiB) | The request is sent with `HttpClient.sendAsync` and the attempt waits at most `attemptTimeout` for the **whole** response (`CompletableFuture.get` with a timeout). On expiry it cancels the future and the attempt is `Transient`. Redirects followed by the client are inside the same bound. The request's own `timeout(…)` is set to the same value, and the client's connect timeout drops to 5 s; whichever fires, the attempt is `Transient`. This is the pattern `HttpImageSource` already uses (search.md 3.7). The compact constructor rejects a zero or negative timeout and a non-positive size. |
| Whether a body is too large | `CappedBody` (a catalog copy of search's body subscriber; `catalog.adapter.out`, package-private) | Collects at most `maxBodyBytes`; one byte more cuts the body and cancels the exchange, so an oversized body is never read in full. The attempt is then `Permanent` ("larger than 16 MiB"). The client may fail the exchange after the cut rather than deliver the cut body; that failure is still reported as too large, never as `Transient` (the race `HttpImageSource` already handles). A body exactly at the limit is kept. |
| What a status means | `ResponseStatus` enum (`OK`, `TRANSIENT`, `PERMANENT`), a rule table like search's `FetchStatus` | 200 is `OK` (as today: only 200 is a success). Every status of 500 or more is `TRANSIENT`. Anything else is `PERMANENT`, **including 408 and 429** (Q15: retrying when rate limited is not sensible, given how time-sensitive processing is). Each constant turns the received response into its `AttemptOutcome`. |
| What one attempt gave | `AttemptOutcome` sealed interface: `Succeeded(String text, HttpHeaders headers)`, `Transient(String reason)`, `Permanent(String reason)`, `Stopped(String reason)` | A result, not an exception (ADR 0004 rule 6): failures are expected outcomes here. Every `IOException` from the exchange (including the attempt timeout) is `Transient`. An interrupt (which the job never sends, ADR 0012) restores the flag and is `Permanent`, so it isn't retried. `Stopped` is what a `Transient` becomes when the stop prevents the next pause or attempt. |
| Whether to try again | The `AttemptOutcome` variant: `AttemptOutcome orElseRetry(Supplier<AttemptOutcome> retry)` | `Transient` calls `retry`; `Succeeded`, `Permanent` and `Stopped` return themselves. So the retry loop never asks what kind of outcome it holds. |
| Whether a stop prevents the next pause or attempt | `RetryPolicy`'s one guard, `unlessStopped(SyncStop stop, Supplier<AttemptOutcome> next, String reason)` (the only conditional in the policy) | Once `stop.stopRequested()` is true it returns `Stopped(reason)` without calling `next` (the reason is the last transient failure's, or "not requested" for a first attempt); otherwise it returns `next.get()`. A retry is two guarded steps: **before the pause**, then **before the attempt**. So a stopped run neither sleeps for nothing nor sends another request. The first attempt of each request is guarded too. After a stop the page can't be handled anyway (`SyncRun` checks the stop before each entry), so a WordPress tag lookup that hasn't started is not worth sending. |
| How many attempts, and the pause between them | `RetryPolicy(int attempts, Duration firstPause, Duration maxPause)` (record, `catalog.adapter.out`, package-private; `RetryPolicy.SYNC` = 3, 1 s, 4 s) | `Duration pauseAfter(int failedAttempts)` = `min(firstPause × 2^(failedAttempts − 1), maxPause)`, so 1 s, 2 s (and 4 s, 4 s … for a longer policy). `AttemptOutcome run(Supplier<AttemptOutcome> attempt, Pause pause, SyncStop stop)` makes the first attempt (guarded), then up to `attempts − 1` more through `orElseRetry`. Each retry is guarded before `pause.pause(pauseAfter(n))` and again before the attempt. The compact constructor requires `attempts ≥ 1`, `firstPause ≥ 0` and `maxPause ≥ firstPause`. No jitter (Q16). |
| How the final outcome becomes the port's answer | `Succeeded AttemptOutcome.body()` on the variant | `Succeeded` returns itself (its `text` and `headers`). `Transient` throws `SourceUnavailable("<reason> (after 3 attempts)")`, which names the last failure. `Permanent` throws `SourceUnavailable("<reason>")`. `Stopped` throws `SourceUnavailable("<reason> (not retried: stop requested)")`. `JsonHttp.get` then parses the JSON as today; unreadable JSON is `SourceUnavailable` and is not retried. |
| How tests control time | `Pause` (functional interface, `catalog.adapter.out`, package-private; `Pause.SLEEP` in production) and package-private constructors `JsonHttp(HttpClient, HttpLimits, RetryPolicy, Pause)`, `WordPressSource(JsonHttp, HtmlToText, Function<Site, URI>)`, `BloggerSource(JsonHttp, HtmlToText, Function<Site, URI>)` | Tests record pauses instead of sleeping, and use a short attempt timeout (a few hundred ms) and a small size limit against WireMock. A scripted `SyncStop` (our port) requests a stop at a chosen point, for example from inside the recording `Pause` or after the n-th attempt. Production constructors are unchanged and use `HttpLimits.SYNC`, `RetryPolicy.SYNC` and `Pause.SLEEP`. `Pause` and `SyncStop` are our own abstractions, so doubles are allowed; the HTTP side is always real (WireMock). |
| How the stop reaches the retry loop | `BlogSource.fetch(…, SyncStop stop)` → `WordPressSource` / `BloggerSource` → `JsonHttp.get(base, path, query, stop)` → `RetryPolicy.run` | A parameter per call, not per instance, so each run's own stop applies (the shutdown `StopRequest`, or a refresh's `RefreshTimebox`). It is a port object, not a flag (ADR 0004 rule 5). |
| How many pages one sync reads | `PageLimit(int pages)` (record, `catalog.domain.sync`; `PageLimit.PER_SYNC` = 50) and `PageLimitReached extends SourceUnavailable` | `void beforeFetch(int pagesFetched)` throws `PageLimitReached` when `pagesFetched` has reached the limit. `SyncRun` calls it just before each `source.fetch(…, stop)`, after the stop check. The existing `catch (SourceUnavailable)` turns it into `PARTIAL` (at least 50 pages were handled), with the message "stopped at the page limit of 50 pages; the listing may continue". So `SyncRun` gains no branch. The compact constructor requires `pages ≥ 1`. |

`JsonHttp.get` then reads as a straight line: build the `GET` → `retry.run(() -> attempt(request), pause, stop)` →
`.body()` → parse.

**What a failure does to the run (unchanged).** Exhausted retries, a permanent failure, a retry prevented by a stop and
the page limit all reach `SyncRun` as `SourceUnavailable`. (A stopped retry is reported as a failure, not as `STOPPED`:
the page couldn't be read, and both follow the same no-withdrawal rules.) AC-CAT-18 to AC-CAT-20 and AC-CAT-22 still apply: `FAILED` on the first page,
otherwise `PARTIAL`. The checkpoint stays at the last fully handled page of an oldest-first source, or is unchanged for
newest-first. Nothing is withdrawn and `markReconciled` doesn't happen. The site's report carries the message, and
the other sites still sync (AC-CAT-26). Because the checkpoint keeps its progress, an oldest-first site that hit the
page limit continues from there on its next incremental sync. A reconcile of a site with more than 50 pages can never
complete, and says so every day in its report (Q17).

**Time bounds and the stop.** Between units the stop is consulted as in phase 1 (before each page and each entry).
Inside a page fetch, the retry loop also consults it before every attempt and every pause (Q14). So once a stop is
requested, a page fetch costs at most **the one attempt already in flight**. What one page fetch can cost the job thread:

| Case | Bound |
|---|---|
| Normal page (today's sites) | Well under a second per request. |
| No stop: one request whose every attempt fails slowly | 3 × 10 s + 1 s + 2 s = **33 s**. |
| No stop: one Blogger page (one request) | 33 s. |
| No stop: one WordPress page (posts listing plus its tag lookups, one per 100 distinct tag IDs; one lookup today) | 33 s per request, so **66 s** with one tag lookup. |
| **After a stop is requested** (shutdown, or a refresh past its budget) | At most the attempt in flight: **10 s**. No pause, no further attempt, and no tag lookup that hasn't started. |
| A whole site sync | At most 50 pages. A source failing every attempt ends the sync at its first failed page, after 33 to 66 s, unless a stop cuts it short. |

- **Shutdown.** The stop is requested first, so a page fetch in flight ends within the attempt in flight (at most 10 s),
  which matches the job's 10 s bound. At the very worst the bound is just reached, and the process exits around the
  fetch with one stderr line, as in phase 1. A page fetch writes nothing, so nothing is lost or half-written.
- **Refresh timebox.** Once the 5 s budget is spent, a refresh overruns by at most one unit: a post with its images, or
  the attempt in flight of a page fetch (**at most 10 s**, so a refresh ends within about 15 s of starting). Without
  the stop reaching the retry loop this could have been 33 to 66 s. Searches don't wait for the refresh (ADR 0014),
  and a page fetch holds no model gate, so the only effect is that a scheduled run that comes due starts that much later.
- **Scheduled and startup runs** have no deadline (Q18), so with no stop a failing source can cost them 33 to 66 s per
  page fetch. The basis for accepting this: those runs are independent of user requests, and searches never wait on the
  job thread (they answer from the current index and only *request* a refresh).

**Out of scope.**
- Image fetching (`search.adapter.out.HttpImageSource`) shares no code with `JsonHttp`. It already bounds the whole
  response (30 s) and its size, and an `Unavailable` image is retried by the next reconcile. Its body subscriber is
  copied, not shared: each context owns its adapters, and `shared` is the published language only (ADR 0006).
- No retry of 408 or 429, no `Retry-After`, no jitter, no circuit breaker and no per-site sync deadline (Q15, Q16, Q18). No limit on the number of tag lookups
  beyond what the response size limit implies.

**Planned changes to `docs/reference/lifecycle.md`** (same PR, `CLAUDE.md` definition of done item 5):
- **5.1, units table, Sync "a page" row:** "Fetch one source page: one or more HTTP requests, each with up to 3 attempts of
  at most 10 s (whole response, body included), 1 s and 2 s apart, and at most 16 MiB of body. No attempt or pause starts
  once a stop is requested. At most 50 pages per site per sync. A page fetch writes nothing."
- **5.1, after the table:** add "Inside a page fetch, the stop is also consulted before every request attempt and every
  pause between attempts (catalog.md 3.7). So after a stop a page fetch ends within the attempt in flight (at most 10 s),
  and the site reports `FAILED` or `PARTIAL` if that attempt failed."
- **5.2, Timebox bullet:** replace "It can overrun by one unit (a page fetch, or a post with its images)." with "It can
  overrun by one unit: a post with its images, or the attempt in flight of a page fetch (at most 10 s), since no retry
  or pause starts after the budget is spent (catalog.md 3.7)."
- **6, last paragraph of the stop:** replace "A page fetch in flight is awaited within the same bound; it writes nothing,
  so if the bound passes the process exits around it (phase 3 bounds the fetch itself)." with "A page fetch in flight is
  awaited within the same bound. Once the stop is requested it makes no further attempt and no pause, so it ends within
  the attempt in flight, at most 10 s (catalog.md 3.7). It writes nothing, so if the bound is reached the process exits
  around it."
- **9, failure modes:** the "HTTP stall" and "transient source failure" rows: "Current handling" becomes "As target.",
  and the target text gains the numbers (10 s per attempt; 3 attempts; 1 s and 2 s pauses; 5xx and transport failures
  only, with 408 and 429 not retried; no retry after a stop; 16 MiB; 50 pages). Two new rows, phase 3: "A response over
  16 MiB: cut off, not read in full, not retried; the site's sync is `FAILED` or `PARTIAL`, nothing withdrawn." and "A
  source that keeps reporting more pages: the sync stops after 50 pages as `PARTIAL`; nothing withdrawn; an oldest-first
  source continues from its checkpoint next time."
- **10, open decisions:** a "Settled in phase 3 (approved by the owner 2026-12-04; catalog.md 3.7, ADR 0015)" table:
  - per-attempt timeout 10 s, connect 5 s;
  - 3 attempts, pauses 1 s and 2 s, cap 4 s, no jitter;
  - transient means transport failures and 5xx; 408 and 429 are not retried;
  - retries consult the stop before each pause and attempt;
  - 16 MiB response size limit;
  - 50-page limit, giving `PARTIAL`;
  - no per-site deadline, because scheduled runs are independent of user requests.
- **1 and 3:** no change. No thread is added or changed: the JDK HTTP client's own threads already existed, and
  `sendAsync` doesn't add any that we own. The job is still never interrupted.

### 3.8 Short Blogger page (server robustness phase 4; approved 2026-12-04)

Review finding sync 2. Owner ruling (2026-12-02): "Short Blogger page: avoid the edge case where possible", for example
by paging on the reported total rather than stopping at a short page; fall back to `SourceUnavailable` (`PARTIAL`, no
withdrawals). Further owner ruling (2026-12-04): "If we can detect that a post has been withdrawn then we should respect
that and remove it from our local index". So unlisted posts are confirmed with the source before any withdrawal (3.9).

Phase 4 has two parts. **Paging** (this section, adapter only) avoids the short page where it can. **Confirmation** (3.9)
makes sure that no listing, short or not, withdraws a post the source hasn't confirmed gone.

**Problem today.** `BloggerSource` wraps its paging rule in `PagingRule.ShortPageEnds`, so **any** page of fewer than
150 entries ends the listing, even when `openSearch$totalResults` says more remain. On a full listing in `RECONCILE`
mode, `SyncRun` then believes it saw every entry and withdraws every stored post it didn't see (`NO_LONGER_LISTED`).
One short page from the feed therefore withdraws live posts until the next complete reconcile lists them again.

**Shape of the paging fix.** Adapter only: `BloggerSource` and `PagingRule` (`catalog.adapter.out`). `SyncRun` already
turns `SourceUnavailable` into `FAILED`/`PARTIAL`, and `PageLimit` already bounds the number of pages (3.7).

Each decision has one owning type, tested there; callers compose them without branching.

| Decision | Owner | Rule |
|---|---|---|
| Which paging rule a Blogger listing follows | `BloggerSource.fetch`, chosen once per response from `changedSince` with `Optional.map(…).orElseGet(…)` (no `if`) | **Changes listing** (`changedSince` present): `ShortPageEnds(PagingRule.from(total, 150), 150)`, exactly as today (Q19). **Full listing** (`changedSince` empty): `EmptyPageStalls(PagingRule.from(total, 150))`. The `ShortPageEnds` wrapper is gone from the full listing. |
| Whether a usable total exists | `PagingRule.from` (unchanged) | A whole number gives `KnownTotal(max(0, n))`; missing or unparseable gives `UntilShortPage(150)` (3.4, unchanged). |
| Whether more entries remain | `KnownTotal.hasMore(reached, received)` (unchanged) | `reached < total`, where `reached` = last start-index read = `start-index + received − 1`. So on a full listing a short page is followed by another request while the total says more, and the listing ends as soon as the total is reached, whatever the page held. |
| Whether an empty page stalls the listing | **New** `PagingRule.EmptyPageStalls(PagingRule rule)` (record, package-private, a `PagingRule` variant) | `hasMore(reached, received)` returns the wrapped rule's answer, except that an **empty page (`received == 0`) for which the wrapped rule says more** throws `SourceUnavailable` ("Blogger feed returned no entries at start-index `reached + 1` before its reported total was reached"). An empty page the wrapped rule calls done (total reached, total 0, or no usable total) simply ends the listing. One decision, one type: no other type checks for an empty page. |
| Where the next page starts | `BloggerSource.nextCursor` (unchanged) | `start-index + received`: advance by the entries **received**, never by the page size. A short page can then only cause entries to be read twice (harmless: the second is `Unchanged`), never skipped. |

`EmptyPageStalls` around `UntilShortPage` never throws (that rule never says more after an empty page), so a full
listing without a usable total keeps today's rule: page until a short or empty page (3.4).

**Termination (full listing).** Every Blogger page fetch of a full listing has exactly one result:
1. no next page (the total is reached, or there is no usable total and the page is short or empty);
2. a next start-index **at least one greater** than this one (the page held at least one entry); or
3. `SourceUnavailable` (an empty page while the total says more, or any failure from 3.7).

So within one sync the start-index strictly increases and the same page is never requested twice. A total that lies:
- **keeps claiming more while pages come back empty**: ends at the first empty page, by rule 3, after one request (no
  retry, because the HTTP exchange succeeded);
- **keeps claiming more while pages hold a few entries each** (or keeps growing): ends at the page limit, 50 pages,
  as `PageLimitReached`, so `PARTIAL` (3.7, AC-CAT-49);
- **shrinks mid-listing**: the page whose own total is reached ends the listing (rule 1). Any stored post that then goes
  unlisted is confirmed before it is withdrawn (3.9, Q21);
- **grows mid-listing**: paging follows the larger total, within the page limit.

At worst a full listing costs 50 page fetches, each bounded as in 3.7, the same bound as today.

**Changes listing (incremental): unchanged.** A short page still ends it, and an empty page ends it without error. No
withdrawal can follow from a changes listing, so the finding doesn't apply there. A change missed by an early end
(older than the entries seen, since Blogger is newest-first) is picked up by the next reconcile, within 24 hours. Whether
`openSearch$totalResults` counts only the entries matching `updated-min` isn't documented, so following
it there could request empty pages and turn every incremental sync into `PARTIAL` (Q19).

**What a stalled listing does to the run.** It reaches `SyncRun` as `SourceUnavailable`: `FAILED` on the first page,
otherwise `PARTIAL`. The Blogger checkpoint (newest-first) is unchanged. `markReconciled` doesn't happen, so the reconcile
is retried on the next run, and the report carries the message (AC-CAT-19, AC-CAT-20). A `PARTIAL` reconcile then runs
the confirmation pass: unlisted posts the source confirms gone are withdrawn, and all others are kept (3.9, AC-CAT-56).
So deletions are honoured even if the total over-reports for good (Q20).

**Tests that change.** `BloggerSourceTest.stops_when_a_page_has_fewer_than_150_entries` asserts the defect (a 2-entry
full-listing page reporting 209 has no next page). It is replaced by AC-CAT-51 (full listing) and AC-CAT-54 (the same page
in a changes listing). `PagingRuleTest`'s `ShortPageEnds` tests stay: the variant is still used for changes listings.

**Lifecycle.** The paging part alone changes nothing in `docs/reference/lifecycle.md`: a stalled listing is one more
`SourceUnavailable`, and the page limit already bounds paging. The confirmation pass does change it (3.9).

**Out of scope (paging).**
- WordPress paging: it pages by page number against `X-WP-TotalPages`, so a short or empty page mid-listing already
  advances to the next page, and the listing ends only at the reported page count. No change.
- Comparing totals across pages of one listing: the source is stateless between pages, and each page is judged by its
  own total.

### 3.9 Confirmed withdrawals (server robustness phase 4, ADR 0016; approved 2026-12-04)

Owner rulings (2026-12-04): "If we can detect that a post has been withdrawn then we should respect that and remove it
from our local index", with the option "Confirm unlisted posts", applied to every full reconcile (Q20, Q21). "401 or 403
should be treated as a signal that the post should no longer be searchable" (Q22). So a post the source answers 401, 403,
404 or 410 for is withdrawn. Any other answer (200, a transient failure, another failure, a stop) keeps it.

**Basis.** Neither platform documents what its single-post resource returns for a deleted or unpublished post. So the
endpoints below are used without a documented contract, and our own WireMock ACs (AC-CAT-58, AC-CAT-59) pin down how each
answer is treated. An answer we don't expect keeps the post (`UNCONFIRMED`), which is the safe side.

**One rule for every reconcile (owner-approved).** Being unlisted never withdraws a post on its own, whether
the listing `COMPLETED` or ended `PARTIAL`. A reconcile withdraws an unlisted post only when the source confirms it `GONE`.
Why one rule rather than "complete listings withdraw as before, partial ones confirm":
- **Safer.** A complete listing can also miss a live post, through an offset shift while the reconcile reads its pages
  (Q21) or through a source bug we haven't seen. Confirmation keeps such a post. A wrong withdrawal deletes the post and
  its index entry, and costs a re-embed when the post comes back. A wrong keep costs at most a day's staleness.
- **Simpler.** One path in `SyncRun` and one set of tests, with no "how was the listing ended?" branch in the withdrawal
  logic.
- **Cheap.** On a complete listing the unlisted posts are the ones deleted since the last reconcile: normally zero,
  occasionally one or two. So a normal reconcile makes no extra requests.
- **Cost of the choice.** A deleted or unpublished post now costs one extra `GET` before it is withdrawn. If a platform
  answers it with something other than 401, 403, 404 or 410, it is kept and counted in the warning, and the next reconcile
  checks it again.

**When the pass runs.** It runs only in `RECONCILE` mode, after a listing that is `COMPLETED` or `PARTIAL`, and only when
`Listing.withdrawalDecision()` is `Withdraw`. That decision is unchanged: a listing with zero entries, or with an
unidentified malformed entry, still suppresses withdrawals and makes no confirmations.
- `FAILED` runs (no page handled) make no confirmations: the source just failed, and every stored post would be unlisted.
- `STOPPED` runs make none: a stop was requested.
- Incremental syncs make none, including a refresh and a first sync with no checkpoint, because they never withdraw.
- `markReconciled` follows a `COMPLETED` listing exactly as before, even when the pass kept some posts unconfirmed. They
  are checked again at the next reconcile. A `PARTIAL` reconcile is never marked.

Each decision has one owning type, tested there; callers compose them without branching.

| Decision | Owner | Rule |
|---|---|---|
| Which runs confirm unlisted posts | `SyncMode` (as for `afterCompleteRun` today) | `RECONCILE` runs the withdrawal step after a `COMPLETED` listing (then `markReconciled`), and after a `PARTIAL` one (no `markReconciled`), through two hooks: `afterCompleteRun(Runnable)` (existing) and a new `afterPartialRun(Runnable)`. `INCREMENTAL` runs neither. `SyncRun.run`'s existing catch already chooses between `FAILED` and `PARTIAL` with one ternary. That ternary now picks between two methods, `failed(message)` and `partial(message)`, and only `partial` calls the new hook, so `SyncRun` gains no branch. |
| Whether withdrawals are allowed at all | `Listing.withdrawalDecision()` (unchanged) | `Suppress` (empty listing, or an unidentified malformed entry): one warning, no confirmations. `Withdraw`: run the confirmation pass. |
| Which unlisted posts are confirmed, in what order, and when the pass ends | New `WithdrawalConfirmation` (`catalog.application`, package-private; `PER_SYNC` = 25, a constructor argument so tests can use a small cap; rejects a cap below 1) | A pipeline over `posts.findIdsBySite(site)` filtered by `!listing.lists(…)`, sorted by post ID: `limit(cap)`, then `takeWhile(no stop requested)`, then `presenceOf`, then `takeWhile(presence doesn't end the pass)`, and each `GONE` post is withdrawn with `NO_LONGER_LISTED` through `PostWithdrawals`. It returns a small tally (withdrawn, confirmed present, not confirmed), from which `SyncRun` takes the withdrawn count and, when "not confirmed" > 0, one `UNLISTED_POSTS_NOT_CONFIRMED` warning. Posts past the cap, posts after an `UNREACHABLE` answer or a stop, and `UNCONFIRMED` posts all count as not confirmed. |
| What an answer means | New `PostPresence` enum (`catalog.application`, public: it is in the port's signature): `GONE`, `PRESENT`, `UNCONFIRMED`, `UNREACHABLE` | Each constant owns `void settle(Runnable withdraw)` (only `GONE` runs it) and `boolean endsPass()` (only `UNREACHABLE` is true). So the pass never switches on the answer. |
| How a final HTTP outcome becomes an answer, for a listing and for a confirmation | Each `AttemptOutcome` variant (`catalog.adapter.out`, 3.7) has two readings: `body()` (listing, as before) and `presence()` (confirmation, new). A new variant is `Gone(String reason)` | **Confirmation** (`presence()`): `Succeeded` → `PRESENT`, `Gone` → `GONE`, `Permanent` → `UNCONFIRMED`, `Transient` (retries exhausted) and `Stopped` → `UNREACHABLE`. **Listing** (`body()`): `Gone` throws `SourceUnavailable("HTTP 403")` (naming its status) exactly as `Permanent` does, so 401, 403, 404 and 410 on a listing request are still permanent failures (AC-CAT-46 unchanged). `Gone` is final: `orElseRetry` returns itself. There is no flag: the caller chooses the reading by calling `JsonHttp.get` (which uses `body()`) or `JsonHttp.presence` (which uses `presence()`), and each variant answers both (ADR 0004 rules 2 and 5). |
| Which statuses mean gone | `ResponseStatus`, the existing rule table, gains `GONE` (401, 403, 404 and 410) ahead of `PERMANENT` | 200 `OK`; 401, 403, 404 and 410 `GONE`; 500 or more `TRANSIENT`; anything else `PERMANENT` (408 and 429 included, as before). `GONE` turns the response into `AttemptOutcome.Gone`. |
| How one confirmation is sent | `JsonHttp.presence(URI base, String path, Map<String,String> query, SyncStop stop)` | A straight line: build the `GET`, then `retry.run(() -> attempt(request), pause, stop)`, then `.presence()`. Same `HttpLimits.SYNC`, `RetryPolicy.SYNC` and stop guard as `get`. The body is not parsed. |
| Which resource is asked for | `BloggerSource.presenceOf`, `WordPressSource.presenceOf` | **Blogger:** `GET /feeds/posts/default/<sourcePostId>?alt=json`, the feed's single-entry URI. **WordPress:** `GET /wp-json/wp/v2/posts/<sourcePostId>` (REST "retrieve a post"), with `_fields=id` to keep the body small. Neither platform documents the answers for a deleted or unpublished post (see **Basis** above). AC-CAT-59 fixes the requests, and AC-CAT-58 fixes how each answer is treated. |

**Bounds.** At most **25 confirmations per site per sync** (`WithdrawalConfirmation.PER_SYNC`).
- A normal reconcile has 0 to 2 unlisted posts, so it makes 0 to 2 extra requests, each well under a second.
- A `PARTIAL` listing from a source failure mid-listing (or the page limit) can leave many posts unlisted. The cap holds it
  to 25 requests, and if the source is still failing, the first `UNREACHABLE` answer ends the pass. So a failing source
  costs **one** extra retry chain, at most 33 s, not 25 of them.
- Worst case with no stop: 25 requests, each answered just inside 10 s, so about 4 minutes. That is the same kind of
  pathological source Q18 accepts for listings.
- After a stop: the pass checks the stop before each confirmation, and the retry loop checks it before each attempt and
  pause. So a stop costs at most the attempt in flight (10 s), as for a page fetch.
- Why 25: it is far above the deletions expected between daily reconciles, and small enough that a partial reconcile adds
  seconds, not minutes. Ascending post ID order is deterministic. If more than 25 posts stay unlisted run after run (only
  a site past the page limit, which none is), the same 25 are checked each time and the rest wait. That is accepted (Q23).

**A stop during the pass.** The pass ends. Posts confirmed `GONE` before the stop stay withdrawn, and each such withdrawal
is a complete unit. The rest are kept and counted as not confirmed. The outcome stays the listing's (`COMPLETED` or
`PARTIAL`), and `markReconciled` follows the rule above. The listing had already ended, so the run isn't reported as
`STOPPED`. The posts not reached are checked at the next reconcile.

**Ports and fakes.** `BlogSource` gains `presenceOf`. The in-memory fake answers `PRESENT` unless scripted, records each
request, and can be scripted per source post ID. Existing tests that expect `NO_LONGER_LISTED` withdrawals (AC-CAT-21,
AC-CAT-24) script `GONE` for those posts. `SyncAllSites`'s `SITE_REMOVED` withdrawals and `NO_LONGER_PUBLIC` are
unchanged: neither depends on a listing.

**Planned changes to `docs/reference/lifecycle.md`** (same PR, `CLAUDE.md` definition of done item 5):
- **5.1, units table:** a new row after "Sync | a page": "Sync (reconcile mode) | **a withdrawal confirmation** | One
  `GET` for one unlisted post's own resource, with a page fetch's limits: up to 3 attempts of at most 10 s, 1 s and 2 s
  apart, at most 16 MiB, and no attempt or pause once a stop is requested. If the source answers 401, 403, 404 or 410, the
  post is withdrawn as one *post* unit. Any other answer keeps the post. At most 25 per site per sync, after a `COMPLETED` or
  `PARTIAL` listing. The pass ends at the first answer that couldn't be obtained (retries exhausted or stopped)."
- **5.1, first bullet after the table:** replace "and in `RECONCILE` mode neither the withdrawal of unlisted posts nor
  `markReconciled` happens." with "and in `RECONCILE` mode no withdrawal confirmation is made, no unlisted post is
  withdrawn, and `markReconciled` doesn't happen. A `PARTIAL` reconcile, unlike a stopped one, does confirm its unlisted
  posts (catalog.md 3.9)."
- **5.1, paragraph after the table:** add "The stop is also checked before each withdrawal confirmation. A stop during the
  confirmation pass ends it: posts already confirmed gone stay withdrawn, the rest are kept, and the site keeps its listing's
  outcome."
- **9, failure modes:** in the "transient source failure", "response over 16 MiB" and "keeps reporting more pages" rows,
  replace "nothing withdrawn" with "only unlisted posts the source confirms gone (401, 403, 404 or 410) are withdrawn, at
  most 25 checked". Add a phase 4 row: "A Blogger page shorter than 150 entries, or an empty one, while the reported total says
  more | A full listing keeps paging from the next start-index. An empty page before the total is `SourceUnavailable`, so
  the run is `PARTIAL`. Unlisted posts are withdrawn only when confirmed gone. | As target. | 4".
- **10:** a "Settled in phase 4 (approved by the owner 2026-12-04; catalog.md 3.8 and 3.9, ADR 0016)" table: unlisted
  posts are confirmed before withdrawal on every reconcile (401, 403, 404 or 410 means gone, anything else keeps the post); at most 25 confirmations per site per sync; the pass ends at the first
  unobtainable answer; a full Blogger listing follows the reported total; the incremental listing is unchanged.
- **1, 3, 4, 6, 7:** no change. No thread, exit path or wait bound changes. A confirmation costs at most the attempt in
  flight after a stop, like a page fetch, which is within the job's 10 s shutdown bound.

### 3.10 Compressed sync responses (ADR 0015 amendment 1; approved 2026-12-05)

An adapter-only change. No aggregate, port, event, outcome or sync rule changes: a decoded body is mapped exactly as
an uncompressed one was.

**Change.** Every sync request (`JsonHttp.get` for listings and tag lookups, and `JsonHttp.presence` for withdrawal
confirmations) sends `Accept-Encoding: gzip` and a `User-Agent` containing `gzip` (the existing `JsonHttp.USER_AGENT`
gains a `(gzip)` token, e.g. `blog-mcp/0.1 (+https://github.com/Sounie/sounie-blog-mcp) (gzip)`). Google documents the
`gzip` User-Agent token as needed for gzip on the Blogger v3 API; it is harmless for the legacy feed and for WordPress
(owner, 2026-12-05). A 200 response's body is decoded according to its `Content-Encoding` header before it is read as
UTF-8 JSON. The point is fewer bytes on the wire for the large listing pages. The owner confirmed with a live check that
Blogger serves gzip; WordPress is unconfirmed (Q24). A platform that doesn't compress changes nothing: its responses
arrive as identity.

**Basis.** The JDK `HttpClient` doesn't decode a `Content-Encoding` itself, and it lets the caller set `Accept-Encoding`.
We rely on its documented API only, and AC-CAT-60 and AC-CAT-61 check both against real HTTP (WireMock, real gzip bytes
from `java.util.zip`).

Each decision has one owning type, tested there; callers compose them without branching.

| Decision | Owner | Rule |
|---|---|---|
| Which coding the response used | `ContentCoding.of(HttpHeaders)` (sealed interface `ContentCoding`: `Identity`, `Gzip`, `Unsupported(String coding)`; `catalog.adapter.out`, package-private) | Chosen **once** per response, from the `Content-Encoding` header, by a small lookup of known tokens (trimmed, ignoring case): absent, blank or `identity` → `Identity`; `gzip` or `x-gzip` → `Gzip`; anything else → `Unsupported` with the header's value. A list of codings (`gzip, br`) is `Unsupported`: we only offered gzip, so it isn't a valid answer. `ReceivedResponse` holds the chosen coding (from its headers, in `of` and in `cut`). |
| How a 200 body becomes the attempt's outcome | Each `ContentCoding` variant: `AttemptOutcome decode(byte[] received, ReceivedResponse response)` | **`Identity`**: `Succeeded` with the bytes as UTF-8, as today. **`Gzip`**: inflate with `GZIPInputStream`, reading at most `maxBodyBytes + 1` decoded bytes (`readNBytes`). More than `maxBodyBytes` is `Permanent(response.tooLarge())`, the existing "larger than … bytes" outcome, so a small body that inflates hugely is never inflated in full. Exactly `maxBodyBytes` is kept. An `IOException` while inflating (bad header, corrupt data, truncated stream, bad checksum) is `Permanent("Corrupt gzip body from <uri>: <cause>")`. **`Unsupported`**: `Permanent("Unsupported Content-Encoding '<coding>' from <uri>")`. Every variant returns a result; nothing is thrown (ADR 0004 rule 6). |
| Where decoding happens | `ResponseStatus.OK` (3.7) | `OK` reads the received body through the response's coding: a cut body is still `Permanent(tooLarge)` as today, otherwise `coding.decode(bytes, response)`. `GONE`, `TRANSIENT` and `PERMANENT` never read the body, so their outcome ignores the coding (a 503 with an unsupported coding is still `Transient`). `ReceivedResponse.text()` gives way to this. |
| How many bytes are received | `CappedBody` (3.7, unchanged) | The received (still compressed) bytes stay capped at `maxBodyBytes`, cut off and never read in full past it (AC-CAT-47 unchanged). |
| Whether to retry | `AttemptOutcome` (3.7, unchanged) | An unsupported coding, a corrupt gzip body and a body that inflates past the limit are all `Permanent`: one request, no pause. On a listing that is `SourceUnavailable` with the reason. On a confirmation (`presence()`) it is `UNCONFIRMED`, so the post is kept and counted in the warning, like a 200 body over the size limit today (AC-CAT-58). |

`Accept-Encoding: gzip` and the `gzip` User-Agent are set in `JsonHttp`'s one request builder, so `get` and `presence`
both send them with no flag.

**Bounds.** Memory per response is at most 16 MiB received plus 16 MiB decoded (plus one byte), instead of 16 MiB. A
gzip bomb costs at most the inflation of 16 MiB of output. The attempt timeout still bounds the exchange; inflating
happens after the body is complete, in memory, and takes milliseconds at these sizes.

**Out of scope.**
- Image fetches (`search.adapter.out.HttpImageSource`) don't send `Accept-Encoding`: images are already compressed
  (AC-CAT-66 pins this). Their handling of a response that is compressed anyway is unchanged.
- `br`, `deflate` and `zstd` are not offered: one coding is enough, and the JDK has no brotli or zstd decoder.
- No change to `docs/reference/lifecycle.md`: no thread, startup, stop or exit behaviour changes, and the bounds per
  attempt are the same.

**Tidy-up in the same PR (behaviour unchanged, no new ACs).** In `catalog.adapter.out`, `JsoupHtmlToText` (the
whitespace `replaceAll("\\s+", " ")`, the line-break `replaceAll` and the `replaceFirst`), `ImageCandidate` and
`ImageExclusion` (`split("\\s+")`) compile their regexes once, as `private static final Pattern` constants. This needs
no new acceptance criteria: the existing tests of text extraction and image extraction (AC-CAT-6, AC-CAT-33 to
AC-CAT-37) must stay green unchanged.

## 4. Domain events

Domain events live in `catalog.domain`. They are raised by `Post` and **published only after the
post has been saved**, in the order the entries were handled. The catalog application maps them
to integration events in `nz.sounie.blogmcp.shared` (published language, JDK types only) for the
in-process event bus. `search` subscribes to those and never imports `catalog.domain` (ADR 0003).

| Event | Trigger | Payload |
|---|---|---|
| `PostPublished` | `Post.publish` (first time this post ID is seen, including a post coming back after withdrawal) | post ID, site ID, canonical URL, title, body, completeness, tags, post images (phase 2), publishedAt, updatedAt |
| `PostRevised` | `Post.revise` with a material change | same full state as `PostPublished`, plus `Set<RevisedAspect> changed` (`TITLE`, `BODY`, `COMPLETENESS`, `TAGS`, `URL`, `PUBLISHED_AT`, and from phase 2 `IMAGES`) so that search can skip re-embedding when only tags or the URL changed |
| `PostWithdrawn` | `Post.withdraw` (reconcile found the post missing; the post was seen as not public; or its site was removed from the configuration) | post ID, site ID, canonical URL, reason |

**Published language for post images (phase 2).** One record,
`nz.sounie.blogmcp.shared.query.CatalogPostImage(String url, String altText, String caption)`, is used by
`CatalogPostPublished`, `CatalogPostRevised` and `CatalogPostState`, each of which gains
`List<CatalogPostImage> images` (document order, no duplicate URLs, alt text and caption empty when
absent, never null). It lives in `shared.query` because ArchUnit lets `shared.query` depend only on
itself and the JDK, while `shared.event` may depend on any `shared` package. `CatalogPostRevised.changed`
may now contain `"IMAGES"`. Search ignores the images until phase 3.

The events carry their full state (event-carried state transfer), so `search` never needs to query
the catalog. Delivery is in-process and at most once, so `search` will need a rebuild path in slice 2 (Q8).

## 5. Context map

- **WordPress REST API and Blogger feed (upstream, external)**: the catalog is a *conformist on transport and an anti-corruption layer on meaning*. Each `BlogSource` adapter translates platform JSON into `SourceEntry`/`PostSnapshot`, so no platform terms (`rendered`, `$t`, `thr$total`, term IDs) leak into the domain.
- **catalog to search (customer/supplier via published language)**: catalog is the supplier. The contract is the integration events in `shared`. `search` depends on `shared` only, and `shared` depends on no context.
- **catalog to mcp adapter (slice 3)**: `get_post` calls the `GetPost` inbound port.

## 6. Platform mapping notes (for the adapter implementers; facts supplied by the lead)

These apply to every site on a platform. The "Verified" facts were checked against the sites used in development
(WordPress `blog2.sounie.nz`, Blogger `blog.elegant-solutions.london`), which also appear in the examples below.

- **WordPress**: `GET /wp-json/wp/v2/posts?per_page=100&page=N&orderby=modified&order=asc[&modified_after=…]`. Pages come from `X-WP-TotalPages`. `date_gmt`/`modified_gmt` are zone-less and mean UTC. `content.protected=true` maps to `NotPublic`. Tag names come only from `/wp-json/wp/v2/tags`, resolving the post's `tags` IDs. The `categories` field is ignored, and `/wp/v2/categories` is never requested (owner decision, Q2). Completeness is always `FULL`.
  - `ChangeOrder` is `OLDEST_FIRST`. Verified: `orderby=modified&order=asc` returned all 20 posts in ascending `modified_gmt` order.
  - `modified_after` must carry an explicit UTC offset, e.g. `2026-09-20T05:00:00Z`. Verified: without a zone suffix, WordPress compares against the site's **local** time (the site is UTC+12). With `Z` or `+00:00`, it compares correctly as UTC.
  - *Optional adapter guidance, not a domain rule:* add `_fields=id,date_gmt,modified_gmt,link,status,type,title,content,tags` to shrink responses. Do the same with `_fields=id,name` on the tag lookup. If used, an adapter test must show that every field the mapping needs is still requested.
- **Blogger**: `GET /feeds/posts/default?alt=json&max-results=150&start-index=N[&updated-min=…&orderby=updated]`. `start-index` is 1-based and advances by the number of entries received. (Phase 4, 3.8) With a usable `openSearch$totalResults`, a **full listing** stops once the entries read reach the total; a short page doesn't stop it, and an empty page before the total is a stalled listing (`SourceUnavailable`). A **changes listing** (`updated-min`) also stops at a page of fewer than 150 entries or with no `entry` key, as before. Without a usable total, both stop at a short or empty page. The source post ID is the digits after `.post-`. Tags come from `category[].term`. `updated-min` is sent as RFC 3339 with an explicit offset.
  - Title: honour `title.type`. If it is `html` or `xhtml`, strip markup and decode entities. If it is `text` or missing, keep `title.$t` verbatim. All 209 real entries are `type: text` (AC-CAT-6).
  - `ChangeOrder` is `NEWEST_FIRST`. Verified: with `orderby=updated` the first of 150 entries was from 2026-04-13 and the last from 2010-01-19. So the Blogger checkpoint advances only after the final page of a complete sync (AC-CAT-4, AC-CAT-19).
  - Body source (owner decision, Q1, option (a)): whoever runs the blog sets its site feed to *Full*, so `/feeds/posts/default` carries `content.$t`, which goes through text extraction with completeness `FULL`. Until then, or whenever an entry has no `content`, the snapshot carries the `summary` with completeness `SUMMARY`. Such posts upgrade through AC-CAT-14. No page scraping and no Blogger API v3.
- **Withdrawal confirmation (phase 4, 3.9):** Blogger `GET /feeds/posts/default/<sourcePostId>?alt=json`; WordPress
  `GET /wp-json/wp/v2/posts/<sourcePostId>?_fields=id`. 401, 403, 404 or 410 means `GONE`, 200 means `PRESENT`, and the
  body isn't read. Neither platform documents its answers for a deleted or unpublished post; our WireMock ACs fix how each
  answer is treated.
- **Compression (3.10, both platforms):** every request sends `Accept-Encoding: gzip` and a `User-Agent` containing
  `gzip` (Google documents that token as needed for gzip on the Blogger v3 API; harmless for the legacy feed), and a 200
  body is decoded by its `Content-Encoding` (identity or gzip; anything else is a permanent failure). Blogger serves gzip
  (owner's live check, 2026-12-05); WordPress is unconfirmed, and identity responses work unchanged (Q24).
- **Post images (phase 2, both platforms):** image extraction reads only the content field (WordPress `content.rendered`, Blogger `content.$t`). Those fields hold only the post content, so navigation, headers and sidebars are excluded by construction. A Blogger `summary.$t` yields no images (3.6).

## 7. Acceptance criteria

### Paging and incremental sync

**AC-CAT-1: First sync of a site with no checkpoint fetches everything.**
Given site `sounie-wp` (WordPress) with no checkpoint, and a source holding 3 published posts updated at T1 < T2 < T3,
When `SyncSite(sounie-wp, INCREMENTAL)` runs,
Then the source is asked for all entries (no `modified_after`), 3 posts are stored, 3 `PostPublished` events are published, the checkpoint is T3, and the report outcome is `COMPLETED` with `published=3`.

**AC-CAT-2: WordPress paging follows `X-WP-TotalPages`.**
Given a WordPress site whose API reports `X-WP-Total: 230` and `X-WP-TotalPages: 3`,
When the site is synced,
Then pages 1, 2 and 3 are requested with `per_page=100`, no page 4 is requested, and 230 posts are stored.

**AC-CAT-3: Empty site.**
Given a WordPress site reporting `X-WP-Total: 0` (or a Blogger feed with `openSearch$totalResults: 0` and no `entry` key),
When the site is synced,
Then exactly one request is made, no posts or events are produced, the checkpoint stays absent, and the outcome is `COMPLETED`.

**AC-CAT-4: Blogger paging by start-index.**
Given a Blogger site whose feed reports `openSearch$totalResults: 209`,
When the site is synced,
Then requests are made with `max-results=150` and `start-index=1`, then `start-index=151`, no third request is made, and 209 posts are stored with source post IDs taken from the digits after `.post-`.
And because the Blogger source is `NEWEST_FIRST`, the checkpoint is **not** saved after the first page, and is set once after the second page to the greatest `updatedAt` seen in the run.

**AC-CAT-5: Incremental sync starts from checkpoint minus overlap margin.**
Given site `sounie-wp` with checkpoint `2026-09-20T01:20:47Z` and the overlap margin of 1 hour,
When `SyncSite(sounie-wp, INCREMENTAL)` runs,
Then the source is asked for entries changed since `2026-09-20T00:20:47Z`, and only the returned entries are applied.
And the WordPress request carries `modified_after=2026-09-20T00:20:47Z` (Blogger: `updated-min=2026-09-20T00:20:47Z` or the `+00:00` form). That is, an explicit UTC offset, never a zone-less value such as `2026-09-20T00:20:47`.

### Mapping and text

**AC-CAT-6: HTML becomes plain text, and entities in titles are decoded.**
Given a WordPress entry with `title.rendered` = `Don&#8217;t &amp; &lt;panic&gt;` and `content.rendered` = `<p>One&nbsp;line</p><script>x()</script><pre>  a\n  b</pre><p>Two</p>`,
When it is applied,
Then the post title is `Don’t & <panic>`, and the body contains `One line`, a paragraph break, the `pre` text with its leading spaces and newline kept, and `Two`, with no `x()` and no tags.
And given an **HTML** title `Hello <em>World</em> &amp; more` (a WordPress `title.rendered`, or a Blogger `title.$t` with `title.type` `html` or `xhtml`), the post title is `Hello World & more` (markup removed, entities decoded).
And given a Blogger **text** title `Generics: List<String> & co` (`title.type` `text` or missing), the post title is exactly `Generics: List<String> & co` (kept verbatim, nothing stripped).

**AC-CAT-7: Timestamps are interpreted as UTC.**
Given a WordPress entry with `date_gmt` `2026-09-20T01:20:47` (no zone), and a Blogger entry with `updated.$t` `2026-03-23T20:53:00.001+00:00`,
When they are applied,
Then the stored instants are `2026-09-20T01:20:47Z` and `2026-03-23T20:53:00.001Z`.

**AC-CAT-8: WordPress tag IDs resolve to tag names, and categories are ignored.**
Given an entry with `tags: [5, 7, 99]` and `categories: [1, 3]`, where `/wp-json/wp/v2/tags` defines tag 5 `java` and tag 7 `Java`, and tag 99 does not exist,
When it is applied,
Then the post's tags are `{java}` (`Java` collapsed as a case-insensitive duplicate), the unknown tag ID 99 is dropped and reported as a `SyncWarning` of kind `SOURCE_NOTE`, the post is **not** skipped, the categories contribute nothing, and no request is made to `/wp-json/wp/v2/categories`.

**AC-CAT-9: Blogger labels become tags.**
Given a Blogger entry with `category: [{term: "DDD"}, {term: " ddd "}, {term: "Java"}]`,
When it is applied,
Then the post's tags are `{DDD, Java}`.

### Change detection

**AC-CAT-10: An unchanged post seen again raises no event.**
Given stored post `sounie-wp:123` and a snapshot with identical `updatedAt` and content,
When it is applied,
Then `revise` returns `Unchanged`, no event is published, and the report counts it as `unchanged`.

**AC-CAT-11: A revised post raises exactly one `PostRevised`.**
Given stored post `sounie-wp:123` with title `Old`, and a snapshot with a later `updatedAt`, title `New` and otherwise identical content,
When it is applied,
Then exactly one `PostRevised` is published with `changed = {TITLE}`, and the stored post has title `New` and the new `updatedAt`.

**AC-CAT-12: A newer timestamp without a material change records the time but raises no event.**
Given stored post `sounie-wp:123` updated at T1, and a snapshot updated at T2 > T1 with identical content,
When it is applied,
Then `revise` returns `Touched`, the stored `updatedAt` is T2, and no event is published.

**AC-CAT-13: A stale snapshot is ignored.**
Given stored post `sounie-wp:123` updated at T2, and a snapshot updated at T1 < T2 with a different title,
When it is applied,
Then `revise` returns `Stale`, the stored post is unchanged, and no event is published.

**AC-CAT-14: Upgrading a summary to the full body is a revision.**
Given stored Blogger post `elegant:371460637286630063` with completeness `SUMMARY`, and a snapshot with the **same** `updatedAt` but completeness `FULL` and a longer body,
When it is applied,
Then one `PostRevised` is published with `changed = {BODY, COMPLETENESS}` (plus `IMAGES` if the full body contains post images, since a summary has none; AC-CAT-38).

### Exclusions, invalid data and failure

**AC-CAT-15: A password-protected WordPress post is excluded.**
Given a WordPress entry with `content.protected: true`,
When it is applied and the post is unknown, then it is not stored, no event is published, and it is reported as skipped with reason `NOT_PUBLIC`;
and when the post was already stored, then it is withdrawn with reason `NO_LONGER_PUBLIC` and one `PostWithdrawn` is published.

**AC-CAT-16: A malformed entry is skipped and reported without aborting the site.**
Given a page of 3 entries where the middle one is malformed, for each of: missing `id`; unparseable `modified_gmt`; canonical URL `http://blog2.sounie.nz/x` (never upgraded to https); canonical URL on another host `https://evil.example/x`,
When the page is applied,
Then the other 2 entries are stored with their events, the malformed entry appears in the report with its source post ID (if readable) and reason, the outcome is `COMPLETED`, and the checkpoint advances as for a normal page.
And this applies to revisions too: if the malformed entry is for an already stored post (for example its canonical URL is now `http://…` or on another host), `revise` rejects it, the stored post is left unchanged, no event is published, and the entry is reported as skipped `MALFORMED`.

**AC-CAT-17: Duplicate canonical URL.**
Given stored post `sounie-wp:123` with URL `https://blog2.sounie.nz/a/`, and an entry for source post ID `456` with the same canonical URL,
When it is applied,
Then `sounie-wp:456` is not stored and is reported with reason `DUPLICATE_CANONICAL_URL`, and `sounie-wp:123` is untouched.

**AC-CAT-18: An HTTP error mid-sync keeps the checkpoint at the last fully handled page (oldest-first source, e.g. WordPress).**
Given an `OLDEST_FIRST` source with 3 pages whose greatest `updatedAt` values are P1 < P2 < P3, and the request for page 3 fails with HTTP 503,
When the site is synced,
Then the posts from pages 1 and 2 are stored with their events, the checkpoint is P2, the outcome is `PARTIAL` with the error in the report, and the next incremental sync asks for changes since P2 minus the margin.

**AC-CAT-19: An HTTP error with a newest-first source leaves the checkpoint unchanged (e.g. Blogger).**
Given a `NEWEST_FIRST` source (the same applies to `UNORDERED`) with checkpoint C and 2 pages of changes, and page 2 fails,
When the site is synced,
Then the posts from page 1 are stored with their events, the checkpoint stays C, and the outcome is `PARTIAL`. When the next sync sees those posts again, it publishes no events for them (AC-CAT-10).

**AC-CAT-20: A failure on the first page fails the sync and changes nothing.**
Given the source fails on page 1,
When the site is synced,
Then no posts change, the checkpoint is unchanged, and the outcome is `FAILED`.

### Reconcile and withdrawal

**AC-CAT-21: A complete reconcile withdraws posts that are no longer listed.**
Given stored posts `sounie-wp:1`, `sounie-wp:2` and `sounie-wp:3`, and a source that now lists only 1 and 3 and (phase 4) confirms 2 `GONE`,
When `SyncSite(sounie-wp, RECONCILE)` completes,
Then `sounie-wp:2` is deleted, one `PostWithdrawn(reason = NO_LONGER_LISTED)` is published, and `lastReconciledAt` is set. (Phase 4: if the source doesn't confirm 2 gone, AC-CAT-55 applies.)

**AC-CAT-22: A reconcile that is incomplete or empty withdraws nothing.**
Given stored posts for a site, and a reconcile that either (a) ends `FAILED`, or (b) completes but lists zero entries,
When it finishes,
Then no post is withdrawn, no withdrawal confirmation is requested, `lastReconciledAt` is not updated, and in case (b) the report carries the warning `EMPTY_LISTING_WITHDRAWALS_SUPPRESSED`.
(Phase 4: a reconcile that ends `PARTIAL` no longer withdraws nothing. It withdraws only unlisted posts confirmed `GONE`, and `lastReconciledAt` is still not updated; see AC-CAT-56.)

**AC-CAT-23: Malformed entries protect against withdrawal.**
Given stored post `sounie-wp:2` and a complete reconcile in which the entry for source post ID `2` is malformed,
When the reconcile finishes,
Then `sounie-wp:2` is **not** withdrawn.
And given a complete reconcile containing a malformed entry whose source post ID cannot be read,
Then no posts of that site are withdrawn in that run, the report carries the warning `UNIDENTIFIED_MALFORMED_ENTRY_WITHDRAWALS_SUPPRESSED`, and `lastReconciledAt` is unchanged, so the reconcile is retried on the next run.

**AC-CAT-24: A withdrawn post that comes back is published again.**
Given `sounie-wp:2` was withdrawn earlier,
When a later sync sees it as available,
Then it is stored and one `PostPublished` is published.

### Configuration and orchestration

**AC-CAT-25: Sites configuration is validated as a whole.**
Given a configuration with two sites both using ID `blog`, one with platform `ghost`, and one with base URL `http://blog2.sounie.nz`,
When it is loaded,
Then `InvalidSitesConfiguration` is raised listing all three violations (duplicate ID, unsupported platform, non-https base URL), and no sync starts. The same exception is raised for an empty site list, an ID that does not match `[a-z0-9-]{1,40}`, a base URL with a query or fragment, and two sites with the same base URL.
And a platform written as `WordPress` or `blogger` is accepted (case-insensitive match).
And given no configuration file at the resolved path (`BLOG_MCP_CONFIG` or `~/.config/blog-mcp/sites.json`), startup fails with `SitesConfigurationMissing` naming that path, and no sync starts.

**AC-CAT-26: Sites sync independently.**
Given two configured sites where the first site's source fails on page 1,
When `SyncAllSites` runs,
Then the second site is still synced, and the result holds one `FAILED` report and one `COMPLETED` report.

**AC-CAT-27: Only one sync per site at a time.**
Given a sync of `sounie-wp` is in progress,
When another `SyncSite(sounie-wp, …)` is requested,
Then it returns immediately with outcome `SKIPPED` and changes nothing.

**AC-CAT-28: A reconcile runs when it is due.**
Given site `sounie-wp` with `lastReconciledAt` 25 hours ago (or never), and site `elegant` reconciled 2 hours ago,
When `SyncAllSites` runs,
Then `sounie-wp` is synced in `RECONCILE` mode and `elegant` in `INCREMENTAL` mode.
And a site reconciled exactly 24 hours ago is not yet due (it must be strictly older). And `SyncAllSites.run(RECONCILE)` reconciles both sites regardless.

**AC-CAT-32: Posts of a site removed from the configuration are withdrawn.**
Given stored posts `old-blog:1` and `old-blog:2` and a checkpoint for `old-blog`, and a valid sites configuration that no longer contains `old-blog`,
When `SyncAllSites` runs,
Then both posts are deleted, two `PostWithdrawn(reason = SITE_REMOVED)` events are published, the `old-blog` checkpoint is deleted, and the configured sites are synced as usual.

### Get post

**AC-CAT-29: Get a post by ID.**
Given stored post `sounie-wp:123`,
When `GetPost` is called with `sounie-wp:123`,
Then the post's ID, site, title, canonical URL, tags, timestamps, body and completeness are returned.

**AC-CAT-30: Get a post by URL, with normalisation.**
Given stored post with canonical URL `https://blog2.sounie.nz/2026/09/20/hello/`,
When `GetPost` is called with `http://BLOG2.sounie.nz/2026/09/20/hello#comments` or with `https://blog2.sounie.nz/2026/09/20/hello/`,
Then that post is returned.

**AC-CAT-31: Unknown or invalid post reference.**
Given no post `sounie-wp:999` and no post at `https://blog2.sounie.nz/nope/`,
When `GetPost` is called with either one,
Then an empty result is returned (not an exception).
And when it is called with `not-an-id` or a non-URL string, then `InvalidPostReference` is raised.

### Post images (phase 2, ADR 0011)

**AC-CAT-33: Post images are recorded in document order with alt text and caption.**
Given a WordPress entry whose `content.rendered` is `<p>Intro</p><figure><img src="https://blog2.sounie.nz/wp-content/uploads/swan.jpg" alt="A black  swan"><figcaption>Swan in the <em>reeds</em></figcaption></figure><p>More</p><img src="https://i0.wp.com/blog2.sounie.nz/grapes.png">`,
When it is applied,
Then the post's images are, in order, (`https://blog2.sounie.nz/wp-content/uploads/swan.jpg`, alt `A black swan`, caption `Swan in the reeds`) and (`https://i0.wp.com/blog2.sounie.nz/grapes.png`, alt empty, caption empty), and the body text is the same as without the images.
And the same holds for a Blogger entry with that HTML in `content.$t`.
And a body with no `<img>`, or an empty body, gives an empty image list.

**AC-CAT-34: Emoji, tiny images and tracking pixels are excluded.**
Given a body containing an emoji `<img class="emoji" src="https://s.w.org/images/core/emoji/15.0.3/72x72/1f600.png">`, a tracking pixel `<img src="https://pixel.wp.com/g.gif" width="1" height="1">`, and a photo `<img src="https://blog2.sounie.nz/wp-content/uploads/swan.jpg" width="1024" height="768">`,
When it is applied,
Then the post has exactly one post image, the photo.
And an `<img class="wp-smiley">` is excluded; an image with `width="63"` (any height) or `height="63"` (any width) is excluded; one with `width="64" height="64"` is kept; and one with `width="100%"` or no size attributes is kept.

**AC-CAT-35: Only https image URLs are kept, after resolving against the canonical URL.**
Given a post with canonical URL `https://blog2.sounie.nz/2026/09/20/hello/` whose body has images with `src` `data:image/png;base64,iVBOR…`, `http://blog2.sounie.nz/a.jpg`, `//i0.wp.com/b.jpg`, `/wp-content/uploads/c.jpg` and `d.jpg`,
When it is applied,
Then the post's images are `https://i0.wp.com/b.jpg`, `https://blog2.sounie.nz/wp-content/uploads/c.jpg` and `https://blog2.sounie.nz/2026/09/20/hello/d.jpg`: the `data:` URI is excluded, and the `http:` URL is excluded rather than upgraded.
And an `src` that is not a parseable URL (e.g. `https://exa mple.com/x.jpg`) is excluded without making the entry malformed.

**AC-CAT-36: `srcset` contributes its largest candidate up to 2048 px, falling back to `src`.**
Given an `<img src="https://x.example/s.jpg" srcset="https://x.example/300.jpg 300w, https://x.example/2048.jpg 2048w, https://x.example/1024.jpg 1024w, https://x.example/4096.jpg 4096w">`,
When it is applied,
Then the image URL is `https://x.example/2048.jpg`.
And when every candidate is wider than 2048 (e.g. only `3000w`), or the candidates use `x` descriptors only, or `srcset` is empty, the image URL is `https://x.example/s.jpg`.
And an `<img>` with no `src` and no qualifying `srcset` candidate contributes no image.

**AC-CAT-37: An image URL is recorded once.**
Given a body where `https://x.example/a.jpg` appears first with alt `First`, then `https://x.example/b.jpg`, then `https://x.example/a.jpg` again with alt `Second`,
When it is applied,
Then the post's images are `a.jpg` (alt `First`) then `b.jpg`.

**AC-CAT-38: A summary body yields no images.**
Given a Blogger entry with no `content` whose `summary.$t` contains an `<img>` with an https URL,
When it is applied,
Then the post has completeness `SUMMARY` and an empty image list.

**AC-CAT-39: A change to the images alone is a revision.**
Given stored post `sounie-wp:123` with images [`a.jpg`], and a snapshot with a later `updatedAt`, identical title, body text, tags, URL and published-at, and images [`a.jpg`, `b.jpg`],
When it is applied,
Then exactly one `PostRevised` is published with `changed = {IMAGES}`, and the stored post has both images.
And the same holds (`changed = {IMAGES}`) when only an image's alt text or caption changed, or when the same images appear in a different order.
And a snapshot with the same images in the same order changes nothing about images (AC-CAT-10, AC-CAT-12).

**AC-CAT-40: Images are part of the published language.**
Given a post published with images (`https://x.example/a.jpg`, alt `Swan`, caption empty),
When the integration events are published and `ListCatalogPosts` is queried,
Then `CatalogPostPublished.images` and `CatalogPostState.images` are each [`CatalogPostImage("https://x.example/a.jpg", "Swan", "")`]. And after an images-only revision, `CatalogPostRevised.images` holds the new list and `changed` is `{"IMAGES"}`.

**AC-CAT-41: Stored posts keep their images, and format-1 files load with no images.**
Given a post with two images, in order, saved by `FilePostRepository`,
When the repository is reopened,
Then the restored post has the same two images in the same order with the same alt texts and captions, and the file has `"format": 2`.
And given a valid post file with `"format": 1` (no `images`), when the repository opens, the post loads with `PostImages.none()`, the file is **not** quarantined, and the storage health stays `HEALTHY`. When a later sync applies a snapshot of that post that has images (even with the same `updatedAt`), one `PostRevised` with `changed = {IMAGES}` is published, and the file is rewritten as format 2 (Q9).
And a file with any other format (missing, or e.g. `3`) is still unreadable and quarantined.

**AC-CAT-42: A refresh sync is incremental for every site, even when a reconcile is due.** (server robustness phase 6; application, fakes of `BlogSource`, the repositories and the clock)
Given site A whose checkpoint was last reconciled 2 days ago, site B whose reconcile is not due, and site C with no checkpoint,
When `SyncAllSites.refresh(SyncStop.NEVER)` runs,
Then every report's mode is `INCREMENTAL`; A and B are fetched from their checkpoints less the overlap margin, and C with no `changedSince`.
And no post of A, B or C is withdrawn as `NO_LONGER_LISTED`, and no checkpoint's `lastReconciledAt` changes.
And `run(INCREMENTAL, SyncStop.NEVER)` on the same state still syncs A and C in `RECONCILE` mode (AC-CAT-28 unchanged).
And given a stored post of a site no longer configured, `refresh` withdraws it with `SITE_REMOVED`, as `run` does (AC-CAT-32).
And (quiet refresh logging) `changedOrFailed()` is true for a report with one post published, one revised, or one withdrawn, and for any `FAILED` or `PARTIAL` report; it is false for `COMPLETED`, `STOPPED` and `SKIPPED` reports that published, revised and withdrew nothing, including one with unchanged or touched posts.

### Resilient sync HTTP (server robustness phase 3, 3.7)

Adapter ACs (43 to 47) run `JsonHttp` and both sources against real HTTP (WireMock: scenarios for sequences of
responses, `withFixedDelay`, `withChunkedDribbleDelay`, `withFault`). They use a short attempt timeout, a small size limit
and a recording `Pause`. The stop is `SyncStop.NEVER` unless an AC says otherwise. Where a test is about `JsonHttp`
alone, it is written once there, not repeated per source.

**AC-CAT-43: An attempt that doesn't complete within the attempt timeout is a transient failure, even after the headers arrived.** (adapter)
Given an attempt timeout of 500 ms, and an endpoint that sends status 200 and its headers at once, then dribbles a valid body over 3 s,
When `JsonHttp.get` is called,
Then each attempt ends at the timeout, 3 requests are made, the recorded pauses are [1 s, 2 s], and `SourceUnavailable` is thrown naming the timeout and "after 3 attempts". The call returns in well under the 9 s the three dribbles would take.
And the same holds when the headers themselves are delayed beyond the timeout (`withFixedDelay`).
And given a body that arrives within the timeout, the response is returned after one request and no pause.

**AC-CAT-44: A transient failure is retried, and a later success is used.** (adapter)
Given an endpoint that answers HTTP 503, then resets the connection, then answers 200 with a valid listing,
When the page is fetched,
Then the page is returned with its entries, 3 requests are made, and the recorded pauses are [1 s, 2 s].
And each of 500, 502 and 504 followed by a 200 gives the page after 2 requests and one 1 s pause.
And this holds through `WordPressSource.fetch` (posts listing and tag lookup) and through `BloggerSource.fetch` (one wiring test each).

**AC-CAT-45: Exhausted retries make the source unavailable.** (adapter)
Given an endpoint that answers HTTP 503 every time,
When `JsonHttp.get` is called,
Then exactly 3 requests are made, the recorded pauses are [1 s, 2 s] (no pause after the last attempt), and `SourceUnavailable` is thrown with a message containing "HTTP 503" and "after 3 attempts".
And what the sync does with it is unchanged: AC-CAT-18 to AC-CAT-20 and AC-CAT-22 (`FAILED` on the first page, otherwise `PARTIAL`; checkpoint rules; nothing withdrawn).

**AC-CAT-46: A permanent failure is not retried.** (adapter)
Given an endpoint that answers HTTP 404 (and, separately, 400, 401, 403, 408, 410 and 429, each followed by a 200 that must not be requested),
When `JsonHttp.get` is called,
Then exactly 1 request is made, no pause is recorded, and `SourceUnavailable` names the status, without "after 3 attempts".
And a 200 whose body is not JSON, or (through the sources) is JSON of the wrong shape (catalog.md 3.4), is `SourceUnavailable` after exactly 1 request.

**AC-CAT-47: A response over the size limit is cut off and not retried.** (adapter)
Given a size limit of 1,024 bytes,
When an endpoint answers 200 with a 1,025-byte body, once with a `Content-Length` and once chunked without one,
Then `SourceUnavailable` says the response is larger than the limit, exactly 1 request is made, and no pause is recorded.
And a body of exactly 1,024 bytes of valid JSON is returned.
And a body of several megabytes is cut off without being read in full: the call returns before a dribbled oversized body has finished sending.

**AC-CAT-48: The retry policy pauses 1 s, then 2 s, doubling up to its cap.** (unit, `RetryPolicy` and `AttemptOutcome`, recording `Pause`, supplier of scripted outcomes)
Given `RetryPolicy.SYNC` (3 attempts, 1 s, 4 s),
When the attempts give `Transient`, `Transient`, `Succeeded`,
Then the result is that `Succeeded`, the supplier was called 3 times, and the pauses were [1 s, 2 s].
And `Transient` × 3 gives the last `Transient` after pauses [1 s, 2 s]; `Permanent` first gives that `Permanent` after 1 call and no pause; `Succeeded` first gives 1 call and no pause.
And a policy of 5 attempts, 1 s and cap 4 s pauses [1 s, 2 s, 4 s, 4 s] when every attempt is `Transient`; a policy of 1 attempt never pauses.
And constructing a policy with 0 attempts, a negative first pause, or a cap below the first pause is rejected; so is `HttpLimits` with a zero or negative timeout or a size limit below 1.
And `ResponseStatus` maps 200 to `OK`; 500, 503 and 599 to `TRANSIENT`; and 201, 204, 301, 400, 404, 408, 429 and 499 to `PERMANENT`. (Phase 4: 401, 403, 404 and 410 map to `GONE` instead, and a listing request treats `GONE` exactly as `PERMANENT`; AC-CAT-58.)
And `Stopped` is final: `orElseRetry` returns it without calling the retry, and `body()` throws `SourceUnavailable` containing "not retried: stop requested".

**AC-CAT-49: A sync stops at the page limit as `PARTIAL`, never `COMPLETED`.** (application, fake `BlogSource` that always reports a next page; `PageLimit` itself is unit tested)
Given an oldest-first site with stored post `sounie-wp:1`, a `RECONCILE`-mode sync, and a source whose every page holds one other entry and reports a next page,
When the site is synced,
Then exactly 50 pages are fetched and handled, no 51st is requested, the outcome is `PARTIAL` with an error naming the page limit of 50 pages, `sounie-wp:1` is not withdrawn (phase 4: the fake answers `PRESENT` to its confirmation), `lastReconciledAt` is unchanged, and the checkpoint is at page 50's greatest `updatedAt`.
And a source of exactly 50 pages whose 50th has no next page `COMPLETES` (boundary).
And `PageLimit.beforeFetch` allows 0 to 49 pages fetched and throws `PageLimitReached` at 50; `new PageLimit(0)` is rejected.

**AC-CAT-50: A stop requested while a request is failing transiently gets no further attempt and no pause.** (unit on `RetryPolicy` with scripted outcomes, a recording `Pause` and a scripted `SyncStop`; plus one adapter test through `JsonHttp` against WireMock)
Given `RetryPolicy.SYNC` and a first attempt that is `Transient` ("HTTP 503"), with the stop requested during that attempt,
When the policy runs,
Then the attempt supplier is called once, no pause is recorded, and the result is `Stopped`, whose `body()` throws `SourceUnavailable` containing "HTTP 503" and "not retried: stop requested".
And given the stop is requested during the first pause (the recording `Pause` requests it), the second attempt is not made: 1 attempt, pauses [1 s], `Stopped`.
And given a stop already requested before the first attempt, no attempt and no pause are made, and the result is `Stopped`.
And given a stop requested during a first attempt that then `Succeeded` (or is `Permanent`), that outcome is returned unchanged: the stop only prevents retries and new attempts.
And (adapter) given an endpoint that always answers 503 and a stop requested after the first request, `JsonHttp.get` makes exactly 1 request, records no pause and throws `SourceUnavailable` "… (not retried: stop requested)".
And (application, existing fakes) `SyncRun` passes its own `SyncStop` to `BlogSource.fetch`: a fake source records the stop it was given, and it is the one passed to `SyncSite.run`. What the run then reports follows AC-CAT-18 to AC-CAT-20 (`FAILED` on the first page, otherwise `PARTIAL`; nothing withdrawn).

### Short Blogger page (server robustness phase 4, 3.8)

Adapter ACs run `BloggerSource` against WireMock (stubs per `start-index`, `Fixtures.bloggerFeed(total, startIndex,
firstNumber, count)`), with `SyncStop.NEVER`. Rule-level cases are unit tests of `PagingRule`; what the sync does with a
`SourceUnavailable` is already covered by AC-CAT-19, AC-CAT-20 and AC-CAT-22 and is not repeated.

**AC-CAT-51: A short page doesn't end a full Blogger listing while the reported total says more remain.** (adapter, plus unit on `EmptyPageStalls`)
Given no `changedSince`, a feed whose page at `start-index=1` holds 100 entries and reports `openSearch$totalResults: 209`, and whose page at `start-index=101` holds 109 entries and reports 209,
When every page is fetched,
Then requests are made at `start-index=1` and `start-index=101` (advanced by the 100 entries received, not by 150), no third request is made, and 209 distinct entries are returned.
And given a single page at `start-index=1` holding 2 entries and reporting 209 (the recorded feed), `fetch` returns a next page at `start-index=3`.
And (unit) `EmptyPageStalls(KnownTotal(209)).hasMore(100, 100)` is true and `hasMore(209, 59)` is false: for a non-empty page it gives the wrapped rule's answer.

**AC-CAT-52: An empty page before the reported total is reached makes the Blogger source unavailable.** (adapter, plus unit on `EmptyPageStalls`)
Given no `changedSince`, a feed whose page at `start-index=1` holds 150 entries and reports 209, and whose page at `start-index=151` has no `entry` key and reports 209,
When the page at `start-index=151` is fetched,
Then `SourceUnavailable` is thrown saying the feed returned no entries at start-index 151 before its reported total was reached, after exactly one request for that page (no retry, no second request for 151).
And the same holds when that page has `"entry": []`.
And given the page at `start-index=1` is empty and reports 5, the first fetch throws `SourceUnavailable` (so the sync is `FAILED`, AC-CAT-20).
And (unit) `EmptyPageStalls(KnownTotal(209)).hasMore(150, 0)` throws `SourceUnavailable`; `EmptyPageStalls(KnownTotal(0)).hasMore(0, 0)` and `EmptyPageStalls(UntilShortPage(150)).hasMore(150, 0)` are false and throw nothing.
And what the sync does with it is the usual handling: `PARTIAL` (or `FAILED` on the first page), checkpoint unchanged, `lastReconciledAt` unchanged (AC-CAT-19, AC-CAT-20). A `PARTIAL` reconcile withdraws only unlisted posts confirmed gone (AC-CAT-56).

**AC-CAT-53: Each page's own reported total decides when a full Blogger listing ends.** (adapter)
Given no `changedSince` and a single page at `start-index=1` that holds exactly 150 entries and reports 150, when every page is fetched, then exactly one request is made (boundary: the total is reached by a full page).
And given page 1 holds 150 entries reporting 209, page 2 (`start-index=151`) holds 59 reporting **220**, and page 3 (`start-index=210`) holds 11 reporting 220, then three requests are made and 220 entries are returned (a growing total is followed).
And given page 1 holds 150 entries reporting 209, and page 2 holds 30 entries reporting **180**, then no third request is made and 180 entries are returned (a shrinking total that is reached ends the listing).
And given no usable total (missing, empty or `many`), a full listing still pages until a short or empty page, and an empty page then ends it without error (3.4, unchanged).
And AC-CAT-3 (total 0, no `entry` key: one request) and AC-CAT-4 (209: requests at 1 and 151 only) still hold.

**AC-CAT-54: A Blogger changes listing still ends at a short or empty page.** (adapter, one wiring test each)
Given `changedSince` present and a page at `start-index=1` that holds 2 entries and reports `openSearch$totalResults: 209`,
When it is fetched,
Then it has no next page and exactly one request is made (behaviour unchanged, Q19).
And given `changedSince` present and a page with no `entry` key reporting 209, it has no next page and no exception is thrown.

### Confirmed withdrawals (server robustness phase 4, 3.9, ADR 0016)

AC-CAT-55 to AC-CAT-57 are application tests with the in-memory fakes. The fake `BlogSource` answers `presenceOf` per
source post ID (`PRESENT` unless scripted) and records every request. AC-CAT-58 and AC-CAT-59 are unit and adapter tests
(WireMock, recording `Pause`, short limits as in 3.7).

**AC-CAT-55: A complete reconcile withdraws an unlisted post only when the source confirms it gone.** (application)
Given stored posts `sounie-wp:1` to `sounie-wp:5`, a `RECONCILE` whose listing `COMPLETES` with only 1 and 3, and a source that answers 2 `GONE`, 4 `PRESENT` and 5 `UNCONFIRMED`,
When the site is synced,
Then confirmations are requested for exactly 2, 4 and 5, in that order, and none for the listed posts 1 and 3.
And only `sounie-wp:2` is withdrawn (one `PostWithdrawn(NO_LONGER_LISTED)`, report `withdrawn = 1`), while 4 and 5 are kept.
And the report carries one `UNLISTED_POSTS_NOT_CONFIRMED` warning counting 1 (post 5); post 4, confirmed present, raises no warning.
And `lastReconciledAt` is set (the listing was complete).
And given every unlisted post is confirmed `PRESENT` (an offset shift hid a live post, Q21), nothing is withdrawn and there is no warning.

**AC-CAT-56: A partial reconcile also withdraws unlisted posts confirmed gone, and only those.** (application)
Given a newest-first site with checkpoint C and stored posts 1, 2 and 3, a `RECONCILE` whose page 1 lists 1 and whose page 2 fails with `SourceUnavailable` (for example a stalled listing, AC-CAT-52), and a source that answers 2 `GONE` and 3 `PRESENT`,
When the site is synced,
Then the outcome is `PARTIAL` with the error, `sounie-wp:2` is withdrawn with `NO_LONGER_LISTED`, 3 is kept, the checkpoint stays C, and `lastReconciledAt` is unchanged.
And when the reconcile ends `FAILED` (page 1 fails), or `STOPPED` (a stop before page 2), or its listing is suppressed (zero entries, or an unidentified malformed entry, AC-CAT-23), no confirmation is requested and nothing is withdrawn.
And an `INCREMENTAL` sync, a refresh, and a first sync with no checkpoint request no confirmation (AC-CAT-42 unchanged).

**AC-CAT-57: The confirmation pass is bounded.** (application, `WithdrawalConfirmation` with the production cap, plus a small-cap unit test)
Given a `PARTIAL` reconcile that leaves 30 stored posts unlisted, all of them `PRESENT`,
When the site is synced,
Then exactly 25 confirmations are requested (`PER_SYNC`), for the 25 lowest post IDs in ascending order, nothing is withdrawn, and the `UNLISTED_POSTS_NOT_CONFIRMED` warning counts 5.
And given unlisted posts 2, 3 and 4 where 2 answers `UNREACHABLE`, exactly one confirmation is requested, nothing is withdrawn, and the warning counts 3.
And given 2 `UNCONFIRMED` and 3 `GONE`, both are requested: 3 is withdrawn and 2 is kept (an `UNCONFIRMED` answer doesn't end the pass).
And given unlisted posts 2 (`GONE`), 3 and 4, with a stop requested after the first confirmation, only 2 is requested and withdrawn, 3 and 4 are kept and counted as not confirmed, and the outcome stays the listing's (`COMPLETED`, with `lastReconciledAt` set).
And constructing `WithdrawalConfirmation` with a cap of 0 is rejected.

**AC-CAT-58: An HTTP answer becomes a post presence.** (unit on `ResponseStatus`, `AttemptOutcome` and `PostPresence`; adapter on `JsonHttp.presence`)
Given `ResponseStatus`, then 401, 403, 404 and 410 are `GONE`, 200 is `OK`, 500 and 503 are `TRANSIENT`, and 400, 402, 405, 408 and 429 are `PERMANENT`.
And `presence()` gives `PRESENT` for `Succeeded`, `GONE` for `Gone`, `UNCONFIRMED` for `Permanent`, and `UNREACHABLE` for `Transient` and `Stopped`. `Gone` is final: `orElseRetry` doesn't call the retry. Its `body()` throws `SourceUnavailable` naming the status.
And `PostPresence.GONE.settle(withdraw)` runs `withdraw`, while the other three don't. Only `UNREACHABLE.endsPass()` is true.
And (adapter) against WireMock, `JsonHttp.presence` returns:
- `PRESENT` for a 200, after 1 request;
- `GONE` for each of 401, 403, 404 and 410, after 1 request with no pause;
- `GONE` after 503, 503, 404: 3 requests, pauses [1 s, 2 s];
- `UNREACHABLE` for 503 every time: 3 requests;
- `UNCONFIRMED` for a 400 or a 429, after 1 request;
- `UNCONFIRMED` for a 200 body over the size limit;
- `UNREACHABLE` with no request when the stop is already requested.
And a 401, 403, 404 or 410 on a **listing** request (`JsonHttp.get`) is still `SourceUnavailable` naming the status, after exactly 1 request and without "after 3 attempts" (AC-CAT-46 unchanged).

**AC-CAT-59: Each source confirms a post at its own resource.** (adapter, one wiring test per source and answer)
Given the Blogger source, when `presenceOf(elegant, 371460637286630063, NEVER)` is called, then exactly one `GET /feeds/posts/default/371460637286630063` with `alt=json` is made; a 404 gives `GONE` and a 200 gives `PRESENT`.
And given the WordPress source, when `presenceOf(sounie-wp, 123, NEVER)` is called, then exactly one `GET /wp-json/wp/v2/posts/123` with `_fields=id` is made, with no tag lookup; a 404 gives `GONE`, a 401 (for example a draft or private post) gives `GONE`, and a 200 gives `PRESENT`.
(The status mapping is tested once, in AC-CAT-58; these tests check only the request and its wiring.)

### Compressed sync responses (3.10, ADR 0015 amendment 1)

Adapter ACs run `JsonHttp` against WireMock with a recording `Pause`, `SyncStop.NEVER` and, where an AC says so, a small
size limit, as in 3.7. Gzip bodies are real gzip bytes made with `java.util.zip.GZIPOutputStream`, served with an explicit
`Content-Encoding` header. Each test must know which coding it receives: if WireMock compresses responses on its own when
a request accepts gzip, the tests turn that off (Q24 note). Coding rules are unit tests of `ContentCoding`; the sources
get one wiring test each. What the sync does with a `SourceUnavailable` is already covered (AC-CAT-18 to AC-CAT-20) and
is not repeated.

**AC-CAT-60: Sync requests offer gzip.** (adapter)
Given any stubbed endpoint,
When `JsonHttp.get` is called, and separately `JsonHttp.presence`,
Then the request WireMock received carries `Accept-Encoding: gzip` and a `User-Agent` containing `gzip`.

**AC-CAT-61: A gzip response is decoded and mapped as before.** (adapter, plus one wiring test per source)
Given an endpoint that answers 200 with `Content-Encoding: gzip` and the gzip of a valid JSON document,
When `JsonHttp.get` is called,
Then the parsed JSON equals the uncompressed document, after 1 request and no pause.
And given the gzip of a WordPress posts page (and of its tag lookup), `WordPressSource.fetch` returns the same entries, tags and next page as the uncompressed page gives.
And given the gzip of a Blogger feed page, `BloggerSource.fetch` returns the same entries and next page as the uncompressed page gives.
And (unit) `ContentCoding.of` gives `Gzip` for `gzip`, `GZIP`, ` gzip ` and `x-gzip`.

**AC-CAT-62: A response with no content coding is used as received.** (adapter, plus unit)
Given an endpoint that answers 200 with a valid JSON body and no `Content-Encoding` header,
When `JsonHttp.get` is called,
Then the parsed JSON equals the body, after 1 request (behaviour as before).
And (unit) `ContentCoding.of` gives `Identity` for no header, a blank header and `identity`.

**AC-CAT-63: An unsupported content coding is a permanent failure.** (adapter, plus unit)
Given an endpoint that answers 200 with `Content-Encoding: br` (and, separately, `deflate` and `gzip, br`), followed by a 200 that must not be requested,
When `JsonHttp.get` is called,
Then exactly 1 request is made, no pause is recorded, and `SourceUnavailable` names the unsupported coding, without "after 3 attempts".
And `JsonHttp.presence` for a 200 with `Content-Encoding: br` gives `UNCONFIRMED` after 1 request.
And a 503 with `Content-Encoding: br` followed by a 200 with no coding is still retried: 2 requests, pauses [1 s], the second response is returned (only a 200 body is decoded).
And (unit) `ContentCoding.of` gives `Unsupported` for `br`, `deflate`, `compress` and `gzip, br`.

**AC-CAT-64: A body that inflates past the size limit is too large and not retried.** (adapter, size limit of 1,024 bytes)
Given an endpoint that answers 200 with `Content-Encoding: gzip` and the gzip (well under 1,024 bytes) of a 1,025-byte valid JSON document,
When `JsonHttp.get` is called,
Then `SourceUnavailable` says the response is larger than the limit, exactly 1 request is made, and no pause is recorded.
And the gzip of a document of exactly 1,024 bytes is returned (boundary).
And the gzip of several megabytes of JSON whitespace is refused the same way without being inflated in full (the decoded bytes read are bounded by the limit plus one; unit on `ContentCoding.Gzip.decode`).
And a gzip body whose **received** size is over 1,024 bytes is still cut off by `CappedBody` (AC-CAT-47 unchanged).
And `JsonHttp.presence` for a 200 gzip body that inflates past the limit gives `UNCONFIRMED`.

**AC-CAT-65: A corrupt gzip body is a permanent failure.** (adapter, plus unit on `ContentCoding.Gzip.decode`)
Given an endpoint that answers 200 with `Content-Encoding: gzip` and a body that isn't gzip (plain JSON bytes), followed by a 200 that must not be requested,
When `JsonHttp.get` is called,
Then exactly 1 request is made, no pause is recorded, and `SourceUnavailable` says the gzip body from that URI is corrupt.
And the same holds for a gzip body truncated before its trailer, and an empty body with `Content-Encoding: gzip`.

**AC-CAT-66: Image fetches don't ask for compression.** (adapter, in `HttpImageSourceTest`, search context; one assertion)
Given an image endpoint stubbed as in the existing image tests,
When `HttpImageSource` fetches the image,
Then the request WireMock received has no `Accept-Encoding` header.

## 8. Decisions and open questions

- **Q1 (resolved 2026-10-01, owner): full Blogger text, option (a).** The owner will switch Blogger Settings, Site feed, "Allow blog feed" to *Full*. There is no scraping and no API v3. `BodyCompleteness` is kept: posts stored as `SUMMARY` before the switch upgrade to `FULL` through AC-CAT-14.
- **Q2 (resolved 2026-10-01, owner): tags only.** WordPress categories are ignored entirely. Only `tags` IDs are resolved, via `/wp-json/wp/v2/tags` (AC-CAT-8).
- **Q3 (resolved 2026-10-01 by the lead against the live sites):**
  - WordPress honours `orderby=modified&order=asc`, so it is `OLDEST_FIRST`.
  - `modified_after` is compared as UTC only when it has an explicit offset, so an explicit offset is now a source contract (3.4, AC-CAT-5).
  - Blogger `orderby=updated` sorts newest-first, so it is `NEWEST_FIRST` (AC-CAT-4, AC-CAT-19).
- **Q4 (resolved 2026-10-01, owner): the overlap margin is 1 hour** (3.2, AC-CAT-5). It does not need to cover timezone offsets (see Q3).
- **Q5 (resolved 2026-10-01, owner): when a site is removed from the configuration, its posts are withdrawn** with `SITE_REMOVED` and its checkpoint is deleted (3.5, AC-CAT-32).
- **Q6 (resolved 2026-10-01, owner): a missing configuration file or an empty site list is a startup error**, not a silent no-op (3.3, AC-CAT-25).
- **Q7 (resolved 2026-10-01, owner): an `http` canonical URL makes the entry malformed.** It is never upgraded to https (3.1 invariant 2, AC-CAT-16).
- **Lead decisions (2026-10-01, recorded at review and encoded in the tests):**
  - An unresolvable WordPress tag ID is a `SyncWarning` of kind `SOURCE_NOTE`, not a skipped entry (AC-CAT-8).
  - An unidentified malformed entry in a reconcile suppresses all withdrawals, raises `UNIDENTIFIED_MALFORMED_ENTRY_WITHDRAWALS_SUPPRESSED` and leaves `lastReconciledAt` unchanged, so the reconcile is retried on the next run (AC-CAT-23).
  - A reconcile is due only when the last one is strictly older than 24 hours (AC-CAT-28).
  - `SyncAllSites.run(RECONCILE)` forces a reconcile of every site (AC-CAT-28).
  - Platform names in the configuration match case-insensitively (AC-CAT-25).
  - `Post.revise(Site, PostSnapshot)` enforces identity and the canonical-URL invariant just as `publish` does (AC-CAT-16).
  - Sources must never report false completeness for a truncated listing (3.4).
  - Titles are plain text. Markup is removed only where the platform declares the title as HTML: always for WordPress `title.rendered`, and for Blogger only when `title.type` is `html` or `xhtml`. Blogger `text` titles are kept verbatim (AC-CAT-6). This was corrected in review loop 2.
- **Q8 (open, lead, for slice 2): event delivery.** Delivery is in-process and at most once, with no outbox. `search` will need a way to rebuild its index from the catalog (for example a `ListPosts` query or a replay), which is out of scope for this slice. *Resolved (slice 2, approved by the owner on 2026-10-02):* a pull contract `shared.query.CatalogPosts`, implemented by the catalog as `ListCatalogPosts`, and a fingerprint-based reconcile in search. See `docs/domain/search.md` section 5, ADR 0005 and AC-SRCH-31.
- **Modeller decisions for post images (phase 2, 2026-10-13, approved by the owner with the ACs):**
  - Alt text and caption are **empty strings when absent**, not `Optional`, following `Title` and `Body` and keeping the `shared` records to plain `String`s. `alt=""` (decorative) and a missing `alt` are not distinguished; ADR 0011's snippet fallback (alt, then caption, then URL) treats both as absent.
  - Tracking pixels are **merged into `TOO_SMALL`**: a declared width or height below 64 covers 1×1 and 0×0. `data:` URIs are **merged into `NOT_HTTPS`**. That leaves three exclusion rules with no overlap; duplicates belong to `PostImages`.
  - Relative and protocol-relative URLs are **resolved against the canonical URL** (always https), so they are kept. Absolute `http:` is excluded, never upgraded (see Q10).
  - Duplicates compare the **exact resolved URL**. Size variants of one picture (e.g. `a.jpg?w=300` and `a.jpg`) are different URLs and both kept.
  - Excluded images are dropped silently: no skipped entry and no `SyncWarning`.
  - Blogger `SUMMARY` bodies yield no images (AC-CAT-38).
  - `CatalogPostImage` lives in `shared.query` and is reused by the events (section 4).
- **Q9 (resolved 2026-10-13, owner): read format 1 as "no images known".**
  - `StoredFormat` reads versions 1 and 2 and always writes 2.
  - A format-1 file restores its post with `PostImages.none()`. It is not quarantined, and storage health is unaffected.
  - The next sync or reconcile that sees such a post revises it if it has images. It publishes `PostRevised` with `changed = {IMAGES}` (invariant 4 applies a same-`updatedAt` snapshot with different content) and rewrites the file as format 2.
  - Images can take up to a day to appear for posts that no incremental sync touches. There is no mass quarantine and no re-publish of every post (AC-CAT-41).
- **Q10 (resolved 2026-10-13, owner): image URLs stay strictly https-only.** There is no `http` to `https` upgrade (AC-CAT-35).
  - Evidence (researcher, 2026-10-13, from the live feeds): all 16 post images across the three sites are already https. WordPress images come via `i0.wp.com` and Blogger images via `blogger.googleusercontent.com`. No `http:`, `//`, relative or `data:` URLs were seen.
  - That check was based on summaries, not a raw grep. The rule can be revisited if `http:` images turn up.
- **Q11 (resolved 2026-10-13, owner): no other caption or lazy-loading markup is read now.** Only `<figure>`/`<figcaption>` captions are read. WordPress `wp-caption`, Blogger `tr-caption`, `data-src` and `data-lazy-src` are not handled.
  - The live WordPress site uses `<figure class="wp-block-image">` with `<figcaption>`, which is covered. It uses `loading="lazy"` with a real `src`, so no lazy-load attribute handling is needed.
  - Blogger wraps images in `div.separator`/`a.imageanchor` and has no captions.
- **Q12 (resolved 2026-10-13, owner): accepted as modelled.** `get_post` shows no images in this phase, and `PostView` is unchanged.
- **Q14 (resolved 2026-12-04, owner; server robustness phase 3): retries see the sync stop.** This reverses the proposal
  to keep retries stop-unaware. Before retrying, the retry loop checks whether a stop has been requested, both before the pause
  and before the next attempt, so a stopped run doesn't sleep for nothing. If one has, the request fails at once as
  `SourceUnavailable`: the run is `FAILED` or `PARTIAL`, and nothing is withdrawn. The stop reaches the adapter as a
  `SyncStop` parameter on `BlogSource.fetch` (a port object, not a flag), passed by `SyncRun` (3.7, AC-CAT-50). After a
  stop, a page fetch costs at most the attempt in flight (10 s), not the 33 to 66 s retry chain.
- **Q15 (resolved 2026-12-04, owner): transient means transport failures and 5xx only.** 408 and 429 are permanent:
  one attempt, no pause. Owner: "Given time sensitivity of processing, retrying when rate limited is not sensible."
  `Retry-After` is not honoured. (This differs on purpose from the image fetch's `FetchStatus`, search.md 3.7.)
- **Q16 (resolved 2026-12-04, owner): the numbers are accepted as proposed:**
  - **attempt timeout 10 s**: several times a normal page fetch, and it equals the job's shutdown bound, so the one attempt
    in flight at a stop still fits;
  - **3 attempts**: the common default; it rides out a blip or a reset connection without tripling a long outage much;
  - **pauses of 1 s then 2 s, doubling, cap 4 s**: standard exponential backoff, short enough that a failing site costs at
    most 3 s of waiting; the cap only matters if the attempts are ever raised;
  - **no jitter**: one client making one request at a time, so there is no herd to spread;
  - **response size limit 16 MiB**: a full WordPress page (100 posts with content) is expected to be a few MiB, so this leaves
    headroom while keeping the buffered body and its parsed tree to a bounded few hundred MB at worst;
  - **connect timeout 5 s** (from 10 s): half an attempt, so an unreachable host fails clearly as a connect failure;
  - **page limit 50**: 5,000 WordPress or 7,500 Blogger posts, 25 times the largest site today (Blogger, 2 pages).
  All are constants, like phase 6's timebox.
- **Q17 (resolved 2026-12-04, owner): reaching the page limit is `PARTIAL`**, not a new outcome. It is a failure to read
  the whole listing, so it must never be `COMPLETED` (3.4, no false completeness). It reuses `SourceUnavailable`'s path, so
  `SyncRun` needs no new branch. An oldest-first site still makes progress across runs through its checkpoint.
- **Q18 (resolved 2026-12-04, owner): no overall deadline per site sync.** Scheduled and startup runs stay untimed. The
  basis: **scheduled runs are independent of user requests**, because searches never wait on the job thread (they answer
  from the current index and only request a refresh). A slow sync therefore delays only later job runs, never an answer.
  The attempt timeout, retry policy, size limit and page limit still bound a misbehaving source, and a refresh keeps its
  5 s timebox, which the stop-aware retries now enforce to within one attempt. A pathological source that answers each
  request just inside 10 s for 50 pages could hold a scheduled run for minutes. That is accepted.
- **Q19 (resolved 2026-12-04, owner; server robustness phase 4): the Blogger changes listing is unchanged.** A short page
  still ends a changes listing (3.8). No withdrawal can follow from one, and a missed older change is caught by the next
  reconcile within 24 hours. Whether `openSearch$totalResults` counts only the entries matching `updated-min` isn't
  documented. If it counts the whole blog, following it would request empty pages and make every incremental sync
  `PARTIAL`.
- **Q20 (resolved 2026-12-04, owner): a total that over-reports for good → confirm unlisted posts on every full
  reconcile.** Owner: "If we can detect that a post has been withdrawn then we should respect that and remove it from our
  local index". Option chosen: "Confirm unlisted posts", applied to every reconcile whose listing is `COMPLETED` or
  `PARTIAL` (the one-rule design, 3.9, ADR 0016). Each stored post a reconcile didn't list is checked at its own resource.
  401, 403, 404 or 410 withdraws it (Q22), and anything else keeps it. So a Blogger reconcile that always stalls still
  honours deletions, though it is never marked reconciled.
- **Q21 (resolved 2026-12-04, owner: closed by Q20's one rule): offset shifts during a reconcile.** Paging by
  `start-index` can skip an entry if a post is deleted, or moved to the front by an update, while a full listing is read.
  The skipped post is confirmed `PRESENT` and kept, so paging needs no change (AC-CAT-55).
- **Q22 (resolved 2026-12-04, owner): 401 and 403 mean gone, for confirmations only.** Owner: "401 or 403 should be
  treated as a signal that the post should no longer be searchable." `ResponseStatus.GONE` covers 401, 403, 404 and 410.
  A confirmation reads it as `PostPresence.GONE`, and a listing request reads it as a permanent failure
  (`SourceUnavailable`), so AC-CAT-46 is unchanged (3.9, AC-CAT-58).
  - Basis: neither platform documents what its single-post resource returns for a deleted or unpublished post.
  - So the endpoints (Blogger `/feeds/posts/default/<id>?alt=json`, WordPress `/wp-json/wp/v2/posts/<id>?_fields=id`) are
    used without a documented contract, and our own WireMock ACs fix how each answer is treated.
- **Q23 (resolved 2026-12-04, owner): the confirmation bounds are accepted.**
  - At most **25 confirmations per site per sync**, in ascending post ID order.
  - The pass ends at the first `UNREACHABLE` answer, so a source that just failed costs one more retry chain (at most
    33 s), not 25.
  - Posts not confirmed either way are kept, reported in one warning, and checked again at the next reconcile.
  - A `PARTIAL` reconcile caused by a failing source still makes its first confirmation.
  - Above 25 unlisted posts per run, the same 25 are checked each time. Only a site past the page limit could hit this,
    and none is.
  All are constants, like phase 3's.
- **Q24 (resolved 2026-12-05, owner): do the live platforms gzip for this client?** The owner confirmed with a live
  check that the Blogger feed (`blog.elegant-solutions.london`) serves gzip. The WordPress REST API (`blog2.sounie.nz`) is
  unconfirmed; the design works either way, because an identity response is unchanged. Also ruled: sync requests send a
  `User-Agent` containing `gzip` from the same request builder (Google documents it as needed for gzip on the Blogger v3
  API; harmless for the legacy feed), folded into AC-CAT-60. Note for the implementer, unverified here: WireMock may
  compress responses on its own when a request accepts gzip (if so, the existing source tests would start receiving
  gzip, and the AC-CAT-60 to AC-CAT-65 tests must turn it off to control the coding).
- **Modeller decisions for compressed responses (3.10; approved by the owner as written, 2026-12-05):**
  - `x-gzip` is treated as `gzip` (HTTP semantics ask recipients to); a blank header and `identity` are identity.
  - A list of codings is unsupported, even when every member is known: we offered gzip alone.
  - A 200 confirmation response with an unsupported coding or an undecodable body is `UNCONFIRMED` (kept, counted in the
    warning), because decoding happens wherever a 200 body is turned into `Succeeded`. The post is kept either way.
  - One limit (16 MiB) for both the received and the decoded body; no separate decoded limit.
- **Q13 (note for phase 3, not a catalog question):** a tracking pixel without declared `width`/`height` cannot be detected without fetching it. Phase 3's `ImageSource` should drop decoded images smaller than 64 px on either side.
