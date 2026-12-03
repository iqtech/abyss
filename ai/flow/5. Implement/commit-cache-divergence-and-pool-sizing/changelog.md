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
