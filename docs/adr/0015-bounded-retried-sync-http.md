# 15. Bounded, retried, stop-aware sync HTTP

Date: 2026-12-04

## Status
Accepted (2026-12-04, by the owner; server robustness plan, phase 3; branch `feature/sync-http-resilience`).

Owner rulings, 2026-12-04 (catalog.md Q14 to Q18):
- retries consult the sync stop, before the pause and before the next attempt (this reverses the proposal to keep them
  stop-unaware);
- only transport failures and 5xx are retried, and 408 and 429 are not: "Given time sensitivity of processing, retrying
  when rate limited is not sensible";
- the numbers are accepted: 10 s per attempt, 5 s connect, 3 attempts, 1 s and 2 s pauses capped at 4 s, 16 MiB, 50 pages;
- reaching the page limit is `PARTIAL`;
- there is no per-site sync deadline, because scheduled runs are independent of user requests.

## Context
- The catalog's blog sources (`WordPressSource`, `BloggerSource`) read the platforms through `JsonHttp`, with one
  `HttpClient.send(…, BodyHandlers.ofString)` per request. The request timeout (30 s) ends once the headers arrive, so
  a source that trickles or never ends its body holds the single `sync-and-reconcile` thread indefinitely and buffers the
  whole body (review findings sync 1, 4 and 5).
- One timeout or reset connection fails the site's sync at once. A source that always reports another page is followed
  for ever.
- Owner ruling (2026-12-02): "Consider timeouts and retrying rather than a single potentially slow attempt impacting
  the sync." Lean scope, well-established patterns, documented API behaviour plus our own tests.
- Phase 1 (ADR 0012) stops the job only between units (a page, a post) and never interrupts it. Shutdown waits 10 s for
  the job. Phase 6 (ADR 0014) timeboxes a refresh at 5 s through the same per-run `SyncStop`.
- `HttpImageSource` (search) already bounds a whole response with `sendAsync` and a timed wait, and caps the body with
  a cancelling body subscriber.

## Decision
1. **Every sync request is bounded per attempt, body included.** `JsonHttp` sends with `sendAsync` and waits at most
   the attempt timeout (**10 s**) for the whole response, cancelling on expiry. The body is collected by a capped
   subscriber that cancels the exchange past the response size limit (**16 MiB**). The connect timeout drops to 5 s.
2. **Transient failures are retried inside the adapter.** A transport failure (any `IOException`, timeout included) or
   HTTP 5xx is transient. Each request gets at most **3 attempts**, with pauses of **1 s then 2 s** (exponential, capped at
   4 s, no jitter). Anything else is permanent and not retried, including 408 and 429. Only `GET`s are sent, so retrying
   is idempotent. Each decision has its own type:
   - `ResponseStatus`: the rule table;
   - `AttemptOutcome`: sealed `Succeeded`, `Transient`, `Permanent`, `Stopped`; the variant decides whether to try again;
   - `RetryPolicy`: how many attempts, how long between them, and the one stop guard;
   - `Pause`: the injectable wait.
3. **Retries consult the stop.** `BlogSource.fetch` gains a `SyncStop` parameter, and `SyncRun` passes its own. Before
   every attempt and every pause, the retry loop checks the stop. Once a stop is requested, no further pause or attempt
   starts, and the request fails as `SourceUnavailable` ("not retried: stop requested"). After a stop, a page fetch
   therefore costs at most the attempt in flight (10 s): within the shutdown bound, and a refresh's overrun beyond its 5 s
   budget is at most one attempt.
4. **The run's outcome rules are unchanged.** `fetch` throws `SourceUnavailable` only once retrying is over or stopped.
   `SyncRun` keeps `FAILED` on the first page, otherwise `PARTIAL`, and nothing is withdrawn.
5. **A sync reads at most 50 pages per site.** `PageLimit` (`catalog.domain.sync`) throws `PageLimitReached` (a
   `SourceUnavailable`) before a 51st fetch, so the sync ends `PARTIAL` and is never falsely `COMPLETED`.
6. **No per-site deadline.** Scheduled and startup runs are independent of user requests: searches never wait on the job
   thread. With no stop, a source failing every attempt costs them 33 s per request (66 s for a WordPress page with one tag
   lookup). That only delays later job runs.
7. All values are constants, like phase 6's.

## Alternatives considered
- **Stop-unaware retries below an unchanged port** (the first proposal). Rejected by the owner: a stop during a failing
  fetch would wait out the full 33 to 66 s retry chain, beyond the shutdown bound and the refresh timebox.
- **Retry in the application layer** (`SyncRun` retrying `BlogSource.fetch`). Rejected: the port would have to say which
  failures are transient, and HTTP status and transport failures are adapter knowledge. Passing the stop down is the
  smaller change.
- **Retrying 408 and 429, or honouring `Retry-After`.** Rejected by the owner: processing is time-sensitive, and the next
  run tries again.
- **A larger single timeout and no retry.** Rejected by the owner's ruling: one slow attempt then decides the run.
- **Jitter, a circuit breaker.** Rejected: one client, one request at a time, three attempts within 3 s.
- **An overall deadline per site sync.** Rejected (decision 6).
- **Sharing `HttpImageSource`'s body subscriber.** Rejected: contexts own their adapters, and `shared` is published
  language only (ADR 0006). The catalog keeps a small copy.

## Consequences
- A trickling or endless response costs at most 10 s per attempt and 16 MiB of buffer. A blip or reset connection no
  longer fails a site's sync.
- With no stop, a source failing every attempt costs the job thread 33 s per request before the site reports `FAILED` or
  `PARTIAL`, instead of failing at once (or hanging, for a stall). After a stop it costs at most the attempt in flight.
- A rate-limited source (429) fails the site at once, and the next run tries again.
- `BlogSource.fetch` and every test fake of it take the extra `SyncStop` parameter.
- A site with more than 50 pages can't complete a reconcile. Its report says so every day, and an oldest-first site
  still advances incrementally across runs.
- `docs/reference/lifecycle.md` sections 5.1, 5.2, 6, 9 and 10 change in the same PR (wording drafted in catalog.md 3.7).
- Image fetching (`HttpImageSource`) is unchanged.

## Amendment 1 (2026-12-05): compressed responses

Status: Accepted (2026-12-05, by the owner; branch `feature/gzip-sync-json`; catalog.md 3.10, AC-CAT-60 to
AC-CAT-66, Q24). The owner confirmed with a live check that Blogger serves gzip; WordPress is unconfirmed, and the design
works either way.

**Context.** Listing pages are the largest responses the job reads (a WordPress page of 100 posts with content is a few
MiB). JSON compresses well. The JDK `HttpClient` neither asks for nor decodes compression on its own. Decision 1's size
bound was written for uncompressed bodies only; once a body can be compressed, a small received body can inflate to far
more than 16 MiB.

**Decision.**
1. `JsonHttp` sends `Accept-Encoding: gzip` and a `User-Agent` containing `gzip` on every sync request (listings, tag
   lookups and withdrawal confirmations), from its one request builder. Google documents the `gzip` User-Agent token as
   needed for gzip on the Blogger v3 API; it is harmless for the legacy feed.
2. A 200 body is decoded by a strategy chosen once from its `Content-Encoding` header: `ContentCoding` (sealed:
   `Identity`, `Gzip`, `Unsupported`). No header is identity. Any coding other than gzip is a permanent failure.
3. **Decision 1's size bound applies twice.** `CappedBody` still caps the received bytes at 16 MiB. Inflating is bounded
   at the same 16 MiB (at most limit + 1 decoded bytes are read), and a body that would inflate past it is the existing
   "too large" permanent failure. A corrupt gzip body is a permanent failure. None of these is retried (decision 2).
4. Image fetches don't send `Accept-Encoding` (images are already compressed).

**Alternatives considered.**
- **No compression** (status quo). Simplest, and still the outcome if the platforms don't gzip for us (Q24).
- **Also offer `br`, `deflate` or `zstd`.** Rejected: the JDK has no brotli or zstd decoder, so this would need a new
  dependency, and `deflate` is ambiguous in practice (zlib or raw). One coding is enough.
- **A separate, larger limit for the decoded body.** Rejected: one number keeps the memory bound obvious (at most 16 MiB
  received plus 16 MiB decoded per response), and 16 MiB of decoded JSON is the size the limit was chosen for.
- **Treat an unsupported coding as identity**, or retry it. Rejected: the bytes can't be read as JSON, and the same server
  will answer the same way at once.

**Consequences.**
- Fewer bytes on the wire for compressible listings: Blogger gzips (owner's live check); WordPress is unconfirmed.
- Peak memory per response rises from 16 MiB to about 32 MiB. A gzip bomb costs at most 16 MiB of output.
- A 200 confirmation with an unsupported coding or a corrupt body is `UNCONFIRMED` (post kept), like a body over the limit.
- No change to the time bounds, the retry policy, the stop or `docs/reference/lifecycle.md`.
