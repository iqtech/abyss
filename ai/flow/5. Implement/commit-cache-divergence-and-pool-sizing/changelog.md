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
