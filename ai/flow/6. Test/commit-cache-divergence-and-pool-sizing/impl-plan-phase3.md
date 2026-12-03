# Impl plan, phase #3: JDBC on its own dispatcher, sized to the connection pool

Issue: `issue.md` (this folder), finding #3. Date: 2026-12-03, on 0.37.3 + phases #1-#2 (`5503e73`).

## Decisions in force

- **Mechanism.** A private dispatcher in `YugabytePersistentStore`:
  `private val io = Dispatchers.IO.limitedParallelism(poolSize)`. No new parameter on `create` or the
  constructor (agreed).
  - [read, kotlinx-coroutines 1.9.0, `jvmMain/Dispatchers.kt:33-61`] "`Dispatchers.IO` has a unique
    property of elasticity: its views obtained with `limitedParallelism` are not restricted by the
    `Dispatchers.IO` parallelism." The doc's own example is a DB pool
    (`Dispatchers.IO.limitedParallelism(100)`, "up to 64 + 100 + 60 threads").
  - `poolSize = runCatching { ysql.unwrap(HikariDataSource::class.java).maximumPoolSize }.getOrDefault(64)`.
    `unwrap`, not `as?`, so a wrapping DataSource (a metrics proxy, see #4) still resolves to the
    Hikari pool. A foreign DataSource keeps 64, today's effective cap.
  - `ponytail:` comment: if a foreign DataSource needs a different budget, add a constructor parameter
    then.
- **What changes for callers.** Thread budget equals connection budget, so a coroutine running on
  `io` always finds a free connection, unless the caller shares the DataSource with other code. The
  queue moves:
  - Before: a caller blocked an IO thread inside Hikari's `getConnection` (up to 30 s), stealing it
    from everything else on `Dispatchers.IO`.
  - After: a caller waits *suspended* in the dispatcher queue. No thread is held, and it can still
    be cancelled while it waits.
  - In the other direction, Hazelcast's blocking calls on the shared `Dispatchers.IO` (worker :198,
    :258, :274, ...) no longer compete with JDBC for IO's 64 threads.
- **Scope: all 12 JDBC sites** in `YugabytePersistentStore` [read]:
  - `withContext`: `loadNode` :132, `loadNodes` :143, `loadEdge` :148, `loadEdges` :153,
    `loadInEdges` :158, `transaction` :165, `batchTransaction` :179;
  - `launch`: `scanNodeIds` (tag) :196, `scanNodeIds` (hash ranges) :208, `scanEdgeIds` :225;
  - `flowOn`: :261 and :292 (`scanNodesOfType`, `loadNodeHistory`).
  
  Scans hold a connection for their whole run, so they belong under the same budget. A scan with
  `parallelism >= poolSize` now queues on the dispatcher instead of in Hikari; the effective limit,
  the connection count, is the same.
- **Shared-state interactions:**
  - The worker's `hopDispatcher` (`Dispatchers.IO.limitedParallelism(hopFanoutParallelism)`,
    worker :104) is an independent view; there's no interaction.
  - Phase #1: the store's `withContext(io)` runs under the worker's `NonCancellable` exactly as
    `withContext(Dispatchers.IO)` did; P1-P4 keep guarding it.
  - `retryTransientAbort`'s `delay` already suspends (it frees the thread, while the connection stays
    held). That's unchanged, and it stays parked.
- **Out of scope:**
  - `YugabyteEphemeralStore` (YCQL). The DataStax driver multiplexes many requests per connection,
    so there's no pool to match. The right fix there is `executeAsync(...).await()`, which holds no
    thread at all, not another view. Parked; to be noted in issue.md.
  - `connectionTimeout`: belongs to #4's `configure` hook.

## Files

| File | Change |
|---|---|
| `abyss-store-yugabyte/src/main/.../YugabytePersistentStore.kt` | `io` view + `poolSize`; the 12 sites use `io` |
| `abyss-store-yugabyte/src/test/.../StoreDispatcherTest.kt` (new) | T1 (red/green, every entry point under a saturated shared IO) + M1 (`-Pperf` measurement) |
| `ai/flow/.../issue.md` | #3: record the parked YCQL `executeAsync` note |

## Steps

1. **Red: T1, no JDBC call may need a shared IO thread.** Live YB, `create(ysqlMaxPoolSize = 8)`, with
   a node, an edge and a tagged node seeded through the store.
   - Saturate `Dispatchers.IO`: launch `max(64, cores)` blockers on it, each waiting on a latch
     (`Thread`-blocking, the way a Hazelcast call is).
   - **Precondition, asserted:** `withTimeoutOrNull(300 ms) { withContext(Dispatchers.IO) {} }` is null,
     so IO is really full and the probe can't pass by accident.
   - Then, for each of the 12 entry points, assert that a call under `withTimeout(5 s)` completes and
     returns the seeded data: `loadNode`, `loadNodes`, `loadEdge`, `loadEdges`, `loadInEdges`,
     `transaction` (saveNode), `batchTransaction`, `scanNodeIds(tag)`, `scanNodeIds()`, `scanEdgeIds()`,
     `scanNodesOfType`, `loadNodeHistory`.
   - Release the latch in `finally`.
   - Expected red: every entry point times out. Record which ones.
2. **Baseline: M1** (`-Pperf`, in the same file, on the pre-fix code). Pool 20, 128 concurrent writers,
   2,000 single-node `transaction` commits, 3 warm-up runs and then the median of 5. Report
   throughput (commits/s) and p50/p99 commit latency for:
   - (a) quiet: nothing else on IO;
   - (b) contended: 64 background loops on `Dispatchers.IO` doing `Thread.sleep(5)` (a stand-in for
     Hazelcast blocking);
   - (c) pool 100 against 64: peak `HikariPoolMXBean.activeConnections`, sampled every 1 ms during a
     burst of 400 concurrent `loadNodes(64 ids)`. Before: at most 64. After: up to 100. Best effort,
     and the number is reported as measured.
3. **Fix:** the `io` view, `poolSize` through `unwrap`, the 12 sites, and the `ponytail:` comment.
   Run T1: green.
4. **After: M1 again.** Report a before/after table. Expectations, to be checked rather than assumed:
   (a) within noise, (b) a large drop in p99 and a throughput gain, (c) peak above 64.
5. **Mutation checks**, each run separately and then reverted:
   - A: `loadNode` back on `Dispatchers.IO`. Expect T1 red on `loadNode` only.
   - B: `transaction`, the same check.
   - C: one `launch` scan site, the same check.
   - D: one `flowOn` site, the same check.
   - E: `poolSize` via `as? HikariDataSource` behind a pass-through wrapper DataSource: a unit-level
     check that `unwrap` resolves the pool size (exposed as `internal`, asserted to be 8, not 64).
6. **Full suite** (`./gradlew build`, YB up). Report the counts.
7. **Record and commit:** a changelog.md line with the red list, the M1 table and the mutation results;
   then a green rollback-point commit on `dev`.
