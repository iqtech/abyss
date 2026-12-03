# Store/cache divergence after commit (cancellation, cache failure); JDBC thread budget and pool metrics

Created: 2026-12-03

Source: a review from a parallel session, checked against the code in this one. There are four findings.
Only #1 and #2 are correctness bugs. #3 and #4 decide how high concurrency N can safely go, and whether
we can measure it, before the backend load test.

## 1. A cancelled caller can commit to the store without updating the cache (critical, confirmed)

### What's found

- `AbyssSchemaWorker.transaction` (`AbyssSchemaWorker.kt:468-492`) calls `persistentStore.transaction`,
  which commits inside `withContext(Dispatchers.IO)` (`YugabytePersistentStore.kt:165`). Blocking JDBC
  can't be interrupted, so the commit lands. `withContext` still discards the result and throws
  `CancellationException` if the caller was cancelled while it ran.
- Arrow 2.0.1 (verified by reading source): `Either.catch` → `raise.catch` → `NonFatal`, and
  `androidAndJvmMain/arrow/core/NonFatal.kt:9` lists `CancellationException` as fatal, so it is re-thrown.
  `populateCache` (:489) never runs.
- Result: the store has the write, but `nodesMap`, `edgesMap` and the adjacency index don't. A populated
  index side is trusted and isn't reloaded, so the entries stay missing.
- It isn't specific to parallel processing. Shutdown, an HTTP handler timeout or a cancelled scope can
  all trigger it today.
- It covers more than the review said. The same race is in `batchTransaction` (:497) and
  `ephemeral` (:530). `YugabyteEphemeralStore` and `HazelcastEphemeralStore` also commit inside
  `withContext(Dispatchers.IO)`.

### Evidence (verified by execution, red)

`abyss-graph/src/test/kotlin/pl/iqtech/abyss/graph/CancelDuringCommitTest.kt` uses a fake store with the
production shape, `Either.catch { withContext(IO) { blocking commit } }`, where a latch stands in for
JDBC. The test cancels the caller while the commit is blocked, then releases the commit. On the pre-fix
code it fails:

    cache must match the store after a committed write expected:<TestNode(...name=x)> but was:<null>

### Proposed solution

In all three worker paths (`transaction`, `batchTransaction`, `ephemeral`), wrap everything from the
store call through `populateCache` in one `withContext(NonCancellable)`. That includes the delete fanout
in the middle. The caller is still cancelled, but only after the cache matches the store. A caller
cancelled just before the commit starts still commits. That's acceptable: the caller can't tell it
apart from a cancel a few microseconds later.
Guard: the probe goes green with the fix, and red again when the fix is removed. Add a probe for
`batchTransaction` and one for `ephemeral` too.

## 2. A failed cache update after commit is never repaired (important, same class)

### What's found

`populateCache` (:613-622) only logs a warning when a cache write fails after the store commit, in both
sync mode and fire-and-forget (`asyncCachePopulation`) mode. There's no repair path. The damage is
wider than missing edges:
- A failed update leaves the old value in `nodesMap`, and it keeps being served. A cache miss falls
  back to the store, but a stale hit doesn't.
- A failed delete means the deleted entity comes back from the cache.
- A failed index write leaves that side incomplete, and a populated side is never reloaded. This is
  inferred from the comment at :578-579 ("an empty index side preloads from the store"); the loader
  itself hasn't been read yet.

More concurrent transactions mean more chances to hit it.

### Proposed solution

Repair, don't return an error. The review's other option, returning Left so the caller retries, is
rejected. The store has committed, so a Left misreports the outcome, and a retry runs the
`modifyNode` lambda's read-modify-write a second time. The idempotent-upsert argument covers the store
row, not the caller's logic.

Repair: when a cache stage fails, evict the affected node and edge keys and mark the affected index
side unloaded, so the next read reloads it from the store. The repair has to hang off the
`exceptionally` callback in fire-and-forget mode too.
Known limit: if Hazelcast itself is down, the eviction can also fail. Log it and rely on the TTL.
Don't add more layers.

## 3. Blocking JDBC runs on the shared Dispatchers.IO (important, limits N)

### What's found

`commitYsql`, `commitYsqlBatched` and every `load*` in `YugabytePersistentStore` (:130-179) run in a
hard-coded `withContext(Dispatchers.IO)`. IO's 64 threads are a per-node cap shared with everything
else that blocks, including Hazelcast fetches in the worker and the adjacency index. Any Hikari pool
size above that budget can't actually be used.
Two smaller issues in the same code:
- `retryTransientAbort` (:446) keeps the connection checked out during its 10-50 ms backoff. This is
  deliberate and documented at :444.
- `create` doesn't expose `connectionTimeout`, so callers wait Hikari's default 30 s with no earlier
  back-pressure.

### Proposed solution

Give the store a private dispatcher, `Dispatchers.IO.limitedParallelism(ysqlMaxPoolSize)`, sized
internally, with no new parameter on `create`. A `limitedParallelism` view of IO isn't bounded by IO's
64-thread cap (kotlinx.coroutines docs; confirm on the pinned version before relying on it). That
keeps the thread budget equal to the connection budget.
- `YugabyteEphemeralStore` (YCQL), parked: the DataStax driver multiplexes many requests over each
  connection, so there's no pool size to match. The right fix there is `executeAsync(...).await()`,
  which holds no thread at all, not another view. (Elasticity was later confirmed in the 1.9.0 source,
  `jvmMain/Dispatchers.kt:33-61`.)
- Backoff holding the connection: parked until the load test shows it matters.
- `connectionTimeout`: covered by the hook in #4.

## 4. No way to see pool waits or commit time (needed before sizing N)

### What's found

`create` (:629-651) builds the `HikariDataSource` internally, with no metrics tracker and nothing
exposed. Nothing times commit and cache population separately. Without both, the load test can't
separate connection wait, commit time and cache time. Running every N twice, with
`asyncCachePopulation` off and then on, only approximates it.

### Proposed solution

- Add one hook to `create`, `configure: HikariConfig.() -> Unit = {}`. It covers
  `metricsTrackerFactory`, `connectionTimeout` and any later pool tuning, instead of one parameter
  per knob.
- In the worker's commit paths, measure two `System.nanoTime()` intervals (store commit, cache
  population) and log them at debug level. Promote this to a metrics API only if the load test shows
  log scraping isn't enough.

## Proposed order

1. #1 across all three paths, with probe guards (a small, contained fix for a bug that exists today).
2. #3.
3. #2, in the same version as #1 if possible.
4. #4, which must be in before the load test runs.
