# Impl plan, phase #4: make pool waits, JDBC time, commit time and cache time visible

Issue: `issue.md` (this folder), finding #4. Date: 2026-12-03, on 0.37.3 + phases #1-#3 (`d26a912`).
Related: TODO 2.35 (`ai/flow/1. Idea/abyssmetrics-callback`, plan `ai-scripts/MetricsCallbackPlan.md`,
agreed 2026-10-26). Sizing guidance this feeds: `ai-scripts/PoolScaling.md`.

The backend load test needs three times separated: **waiting for a connection, the JDBC work, and cache
population.** Three pieces provide them.

## Decisions in force

### D1. `configure: HikariConfig.() -> Unit = {}` on `YugabytePersistentStore.create`

- Applied **last**, after Abyss's defaults and before `HikariDataSource(...)` is built. Covers
  `metricsTrackerFactory` / `metricRegistry`, `connectionTimeout`, `maxLifetime` and anything later,
  with one parameter instead of one per knob (agreed in issue.md).
- Interaction with phase #3: `poolSize` reads the built pool through `unwrap`, so a `configure` that
  changes `maximumPoolSize` also resizes the dispatcher. Guarded by probe C1.
- Interaction with Abyss defaults: `configure` can override `driverClassName`, `load-balance` and the
  rest. That's intended (the host is in charge); the KDoc says so.

### D2. Store-level JDBC timing: the gap #3 opened

- **Why it's needed.** After phase #3, the dispatcher has one thread per connection, so Hikari's acquire
  time reads close to zero. The wait now happens in the store dispatcher's queue (`PoolScaling.md` §5),
  and nothing outside the store can see it apart from the run time. A host decorator around
  `AbyssStoreLike` sees queue plus run as one number.
  - This invalidates 2.35 §8's parking of "store-layer callbacks (retries, pool waits)" behind driver
    metrics. §8 gets corrected in step 6.
- **Shape**, in `abyss-store-yugabyte`, kept separate from the graph-level `AbyssMetrics`:
  ```kotlin
  // Called once per JDBC call. Contract as AbyssMetrics: cheap, non-blocking; a throwing listener is caught and logged.
  interface YsqlStoreMetrics {
      fun call(op: YsqlOp, queuedNanos: Long, runNanos: Long, failed: Boolean) {}
      companion object { val NONE: YsqlStoreMetrics = object : YsqlStoreMetrics {} }
  }
  enum class YsqlOp { LOAD_NODE, LOAD_NODES, LOAD_EDGE, LOAD_EDGES, LOAD_IN_EDGES, COMMIT, COMMIT_BATCH }
  ```
  - `queuedNanos` runs from the call to the start of the block on `io`. `runNanos` is the block itself,
    including connection acquire and `retryTransientAbort`'s retries and backoff.
  - Primitives, with the unit in the name, as in 2.35 §3.
  - `metrics: YsqlStoreMetrics = NONE` on the constructor and on `create`.
- **Sites:** the 7 `withContext(io)` sites go through one private helper
  `onIo(op) { ... }` that takes the two `nanoTime` deltas and calls the listener inside a try/catch.
  The 5 scan and stream sites (`launch`, `flowOn`) aren't timed: they're admin and streaming paths, and
  their lifetime is the consumer's, so "run time" means nothing there. Marked with a `ponytail:` comment.
- **Retries:** the 40001 retry count isn't in this callback; it shows as `runNanos`. A separate
  `retry` event is parked until the load test shows the run-time tail needs explaining.

### D3. Worker write-path events: the 2.35 subset, implemented now

- `AbyssMetrics` exactly as agreed in 2.35 §3, minus the read-side methods. They are added later under
  2.35; adding default methods is source-compatible. Now:
  `commit(kind, ops, failed, storeNanos)`, `cachePopulation(...)`, `deleteFanoutFailed(kind)`,
  `batchPartiallyCommitted(committed, total)`.
- Call sites as 2.35 §4. Wiring as 2.35 §6: `metrics: AbyssMetrics = NONE` on `AbyssSchemaWorker` and the
  four public constructors (`AbyssGraphSchema`, `SingleSchemaGraph` (passes through to
  `AbyssGraphSchema`), `HomogeneousSchemaGraph`, `HeterogeneousSchemaGraph`). One catching helper for
  listener calls.
- **Amendment to the agreed signature, because phase #2 changed `populateCache`:**
  - `cachePopulation(ops: Int, failedOps: Int, nanos: Long)` instead of `failed: Boolean`. Phase #2
    already knows per op which failed, so the count costs nothing and says more.
  - New: `cacheRepair(ops: Int, unrepairable: Int, failed: Boolean, nanos: Long)`, fired only when
    `failedOps > 0`. `unrepairable` is the cache-only Left case; `failed` is a repair that itself failed
    (the "stays stale" log).
  - Both fire once per `populateCache`, in sync mode after the await and in async mode from the existing
    `outcome.whenComplete`. 2.35 §5's `allOf` rework already happened in phase #2; §5 gets updated.
- Phase #1 interaction: the events fire inside `NonCancellable`, so a cancelled caller still reports
  what was committed. That's correct, and it's covered by the listener contract (cheap, non-blocking).

## Open questions (answer before step 2)

- **Q1.** D3 implements the write-path subset of 2.35 now and leaves the read side (storeLoad,
  adjacencyPreload, outScanVerdict, evictedEdgesHealed) for 2.35 itself. My proposal: yes. The load
  test needs only the write path, and the read side has its own probes and benchmark already planned.
  Alternative: all of 2.35 in this phase.
- **Q2.** The signature amendment in D3 (`failedOps: Int`, new `cacheRepair`). My proposal: yes.

## Files

| File | Change |
|---|---|
| `abyss-store-yugabyte/src/main/.../YugabytePersistentStore.kt` | D1 `configure`; D2 `metrics` param, `onIo` helper at the 7 sites |
| `abyss-store-yugabyte/src/main/.../YsqlStoreMetrics.kt` (new) | interface + `YsqlOp` |
| `abyss-graph/src/main/.../AbyssMetrics.kt` (new) | write-path interface + `CommitKind` |
| `abyss-graph/src/main/.../AbyssSchemaWorker.kt` | call sites, catching helper, `metrics` param |
| `AbyssGraphSchema.kt`, `SingleSchemaGraph.kt`, `HomogeneousSchemaGraph.kt`, `HeterogeneousSchemaGraph.kt` | `metrics` param wiring |
| `abyss-store-yugabyte/src/test/.../StoreMetricsTest.kt` (new) | C1, S1-S4 |
| `abyss-graph/src/test/.../WriteMetricsTest.kt` (new) | W1-W7 |
| `ai-scripts/MetricsCallbackPlan.md` | §3/§5 amended, §8 corrected, status: write path done under this issue |
| `ai/flow/1. Idea/abyssmetrics-callback/idea.md` | note: write path delivered by this issue, read side remains |

## Steps

1. **Compile-red stubs.** Add both interfaces with `NONE` and the params, with no call sites yet, so
   the probes below compile and fail on assertions (2.35 §7's approach).
2. **Red probes.** Counting listeners; inputs with odd counts; no assertion on absolute times beyond
   `> 0`.
   - **C1:** `create(ysqlMaxPoolSize = 20, configure = { maximumPoolSize = 5; metricsTrackerFactory =
     counting })`. `store.poolSize == 5`, and after one `loadNode` the tracker recorded at least one
     acquire. This proves `configure` ran last and reached the pool.
   - **S1:** `loadNode`, `transaction` (3 ops), `batchTransaction` → one `call` each, with the right
     `YsqlOp`, `runNanos > 0` and `failed = false`.
   - **S2:** queue wait is real. Pool 1, 25 concurrent `loadNodes(32 ids)`: 25 calls reported, and
     `max(queuedNanos) >= min(runNanos)` (with one connection, someone had to wait at least one other
     call's run). Plus `sum(queued) > 0`.
   - **S3:** failure. Drop the schema's `nodes` table, then `loadNode` → `call(LOAD_NODE, failed =
     true)`, and the result is a Left.
   - **S4:** a throwing listener → `loadNode` still returns the seeded node.
   - **W1:** `transaction` with 3 ops → `commit(TRANSACTION, 3, false, storeNanos > 0)` once, and
     `cachePopulation(3, 0, nanos > 0)` once.
   - **W2:** the same through `batchTransaction` and `ephemeral` → `CommitKind` BATCH / EPHEMERAL.
   - **W3:** a `FailOnce` interceptor (from `CacheRepairTest`) on one of 3 ops →
     `cachePopulation(3, 1, ...)` and `cacheRepair(1, 0, false, ...)`.
   - **W4:** async mode with W3's fault → each event fires exactly once (poll up to 5 s), after the
     transaction has returned.
   - **W5:** a store fake that returns `BatchPartiallyCommitted(2, ...)` from a 5-op batch →
     `batchPartiallyCommitted(2, 5)`.
   - **W6:** an ephemeral store fake whose delete fanout returns Left on `removeNode` →
     `deleteFanoutFailed(TRANSACTION)`; the commit is still Right.
   - **W7:** a throwing listener → the commit is Right and the cache is populated (`g.node` returns
     it).

   Run. Record each red message in changelog.md.
3. **Implement** D1, D2 and D3. Green.
4. **Mutation checks**, each run separately and reverted:
   - drop `configure` from `create` → C1;
   - `onIo` measuring from block start (no queue time) → S2;
   - remove each worker call site in turn → its W probe;
   - remove the listener try/catch → S4 / W7.
5. **Measure** (perf rule; the overhead of the hooks themselves). `StoreDispatcherTest` M1(a) with `NONE`
   against a counting listener on both layers, 3 runs each, against the phase #3 numbers. Expectation, to
   check: within the run-to-run spread (four `nanoTime` calls and two virtual calls per commit).
6. **Docs:** amend `MetricsCallbackPlan.md` §3/§5/§8, the idea note, and `PoolScaling.md` §5 (point to
   the hook).
7. **Full suite**, changelog line, and a green rollback-point commit on `dev`.
