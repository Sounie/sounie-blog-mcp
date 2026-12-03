# 14. Search-triggered refresh and a fair model gate

Date: 2026-12-03

## Status
Accepted (2026-12-03, by the owner; server robustness plan, phase 6; branch `feature/search-triggered-refresh`). It adds a third kind of job run to ADR 0012's job, and reverses the deferral of `ModelGate` fairness (ADR 0010
decision 7) for search against indexing only, by the owner's explicit opt-in.

Owner rulings, 2026-12-03:
- the 5 s timebox and the 5-minute minimum interval are constants, not settings;
- requests inside the window are dropped, not deferred;
- `gemma2-server` keeps one request per post for now; revisit if a post is measured at over about 1 s;
- refreshes log quietly: a site's stderr line only when it published, revised or withdrew a post, or failed
  (`SyncReport.changedOrFailed()`). Scheduled and startup runs keep their current logging.

## Context
- A post published since the last run appears only at the next scheduled run (default every 24 h) or after a restart.
- Searches and indexing share the provider's model lock. With in-process `gemma2` the lock was not fair: the job thread took it
  back each time it released it, so a waiting search was held for up to a whole post (2 s measured).
- Owner request (plan, phase 6): searches answer at once and *request* an incremental refresh on the job thread; requests
  coalesce (at most one pending, none within a minimum interval of the last); a refresh is timeboxed and stops at a unit
  boundary through the per-run stop port from ADR 0012; a waiting query goes before the next indexing model call.
- Owner rulings: lean scope; well-established patterns; one agent at a time; documented API behaviour plus our own tests; no new
  cross-process locking.

## Decision
1. **A refresh is a third kind of run on the one job thread.** `JobTimer` gains `runOnce(task)`, which `ExecutorJobTimer` runs on
   its single-thread executor. So a refresh never overlaps the startup run, a scheduled run or another refresh, and the
   fixed-delay schedule is unchanged. After the timer is stopped, `runOnce` is ignored.
2. **Requests coalesce in one pure state type.** `RefreshState` (`Idle` or `Pending`, each holding the start of the last run of any
   kind) decides whether a request is accepted: only from `Idle`, and only at least **5 minutes** after the last run started. An
   ignored request is dropped, not deferred. `RefreshRequests` (`app`) holds the state atomically and hands exactly one task to the
   timer per accepted request. The tools see only a `Runnable`, called after `search_posts` or `find_posts_like_image` has its
   outcome; `get_post` doesn't call it.
3. **A refresh is catalog's refresh sync under a timebox.** `SyncAllSites.refresh(SyncStop)` syncs every site `INCREMENTAL`
   without the per-site `RECONCILE` upgrade, and there is no reconcile step. `RefreshTimebox` (`app`) implements `SyncStop`: true
   5 seconds after the refresh starts, or once the app's `StopRequest` is requested. The post in flight always finishes and is
   saved. Images are indexed as in any sync.
4. **The model gate is fair.** `ModelGate` uses `new ReentrantLock(true)`. Only the job thread indexes, so once it releases the
   lock it queues behind any query already waiting. A query waits for at most the indexing call in progress: one passage or image
   for `gemma2`, one post's batch for `onnx` and `gemma2-server`. `gemma2-server` uses a `ModelGate` in place of its own
   `MODEL_LOCK` (it never shuts it down).

## Alternatives considered
- **An explicit query-first gate** (a separate `callForQuery`, with indexing waiting while any query waits). Rejected: callers
  would need a new API, and with a single indexing thread the fair lock gives the same bound. Strict priority could also starve
  indexing under a stream of queries.
- **Deferring a request made inside the minimum interval** (scheduling it for when the interval ends). Rejected for now: it needs
  delayed scheduling and cancellation for little gain. The run that started less than 5 minutes ago has synced or is syncing, and
  the next search after the window asks again.
- **Finer model calls for `onnx` and `gemma2-server`** (one gate call per passage). Rejected for now: it would give up LangChain4j's
  batching (ADR 0005) and the server's batch request, and BGE-small posts are fast. Revisit if a measured post takes over a second.
- **Excluding images from refresh indexing.** Rejected: it needs a per-run switch inside indexing, and search priority already
  bounds what a refresh costs a search.
- **A reconcile in each refresh, or keeping the `RECONCILE` upgrade.** Rejected: a full pass can't fit a 5 s budget. The untimed
  scheduled run keeps reconciles.

## Consequences
- A newly published post is searchable on the follow-up search, rather than after up to a day.
- A search waits for at most one indexing model call, for scheduled runs and refreshes alike. In `onnx` and `gemma2-server`
  that call is a whole post.
- The blogs see at most one extra incremental listing per site every 5 minutes, and only while an agent is searching.
- A refresh can overrun its budget by one unit (a page fetch, or a post with its images). Unfinished work goes to the next
  refresh or scheduled run. A newest-first source that is stopped keeps its checkpoint, so the next refresh lists the same entries
  again, but they are now unchanged, so it gets further each time.
- The job thread is busier during agent sessions. The scheduled run can be delayed by at most one refresh.
