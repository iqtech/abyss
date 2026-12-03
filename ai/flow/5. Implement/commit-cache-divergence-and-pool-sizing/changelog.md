# Changelog

- 2026-12-03: 0. Issues -> 2. Discuss
- 2026-12-03: 2. Discuss -> 3. Backlog
- 2026-12-03: 3. Backlog -> 4. Plan
- 2026-12-03: 4. Plan -> 5. Implement
- 2026-12-03: phase #1 implemented (worker: ensureActive + withContext(NonCancellable) in transaction,
  batchTransaction, ephemeral). Red before fix: P1a stale "b" served, P1b and P2 side {a-b, a-d} missing
  a-c, P1c deleted node served from cache, P3 nodesMap null. P4 passed pre-fix (the store's own
  withContext(IO) entry check covered it); it guards the regression NonCancellable would introduce.
  Mutations: A (no NonCancellable in transaction) red P1a-c only; B (batch) red P2 only; C (ephemeral)
  red P3 only; D (no ensureActive in transaction) red P4 only. ensureActive in batchTransaction and
  ephemeral has no dedicated probe. Full build green: abyss-graph 421, abyss-store-yugabyte 110, 0 failed.
- 2026-12-03: P4 split into P4a (transaction), P4b (batchTransaction), P4c (ephemeral). Mutations: drop
  ensureActive from transaction / batchTransaction / ephemeral turns only P4a / P4b / P4c red. Full build
  green: abyss-graph 423, abyss-store-yugabyte 110, 0 failed.
- 2026-12-03: phase #2 implemented. Q1 = Left in cache-only mode (cane). Spike: a throwing MapInterceptor
  fails setAsync, removeAsync, and entry-processor add and drop, so no fault seam was needed. Red before
  fix: R1 stale "b" served, R2 deleted "e" served, R3 side {a-d, a-b} missing a-c, R4 index kept removed
  neighbor d (outEdges was already correct pre-fix: the value-heal path masked it; only the key-only
  index read caught it), R5 async never reached b2, R6 cache-only returned Right. Mutations: A (repair
  no-op) red R1-R5; B1 (no drop on AddEdge) red R3 only; B2 (no drop on RemoveEdge) red R4 only; C
  (settle only the first stage) red R3, plus R4 by timing (fault fired after the assertion); D (repair in
  cache-only) red R6 only. Fakes moved to TestStores.kt. Full build green: abyss-graph 429,
  abyss-store-yugabyte 110, 0 failed.
- 2026-12-03: phase #3 implemented. YugabytePersistentStore: io = Dispatchers.IO.limitedParallelism(poolSize),
  poolSize resolved via unwrap(HikariDataSource), else 64; all 12 JDBC sites moved onto it.
  T1 red before the fix: all 12 entry points timed out under a saturated shared IO. First probe version hung:
  a caller queued behind a saturated IO can't be cancelled out of withContext (it waits for its body), so
  T1 awaits each call through a separate async.
  M1 (pool 20, 128 writers, 2000 commits, median of 5; 3 runs each before/after):
  (a) quiet 2892/2807/2872 -> 2610/2924/2821 commits/s (within spread), p50 31-33 -> 43-46 ms,
  p99 127-128 -> 61-66 ms. (b) contended 2861/2741/2858 -> 2397/2448/2446 commits/s (-14%),
  p99 86-93 -> 62-66 ms.
  Cause of (b), measured: the background IO load ran 2098 it/s before vs 12447 after (ceiling 12800).
  Before the fix, JDBC callers blocked in Hikari held IO slots and starved the Hazelcast stand-in to 16%
  of its demand. The commit drop is that neighbour running again on the same CPU.
  Refuted: dispatcher width 2x pool (contended ~2465, p99 106 ms), so width stays = pool.
  (c) pool 100: peak active connections 64 -> 100 (IO cap gone); 92 -> 96 commits/s of 50 nodes, so the
  single-node container, not connections, limits throughput.
  Mutations: loadNode / transaction / scanEdgeIds launch / scanNodesOfType flowOn back on Dispatchers.IO
  each turn only their own T1 entry red; a cast instead of unwrap turns E red (64, not 7).
  Full build green: abyss-graph 429, abyss-store-yugabyte 114, 0 failed.
