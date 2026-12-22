# modifyEdge deletes and re-inserts when the key doesn't change

Created: 2026-11-02

## Symptom

`modifyEdge` always emits `RemoveEdge` + `AddEdge`, in both buffers (`AbyssGraphSchema.kt:372`, `:395` as of 0.37.5).
That is only needed when the transform moves the key. It was built for retargeting (TODO 1.4, "A→B
becomes A→C"), where `(from_id, to_id, type)` really does change, and has had this shape since the initial
commit. Editing a value on the same key took the same path because nothing compares the keys.

## What the delete costs on a same-key modify

- **Store:** 2965 ms against 2037 ms, 1001 events on one edge, one transaction each. The upsert is **31%
  faster** (`EdgeHistoryProbeTest` "modifyEdge shape", `-Pperf`, dev YB, median of 5, tag held stable).
- **`version` and history:** the delete resets the row, so edges can't carry a version and any edge history
  would hold one row. This is VersionGuard Q3, and it blocks both edge history and the edge guard.
- **Cache (by reading):** `AddEdge` already overwrites `edgesMap`, and the adjacency add goes into a set
  with the same entry. Remove then add does the work twice, on the same entry, through `populateCache`.
- **Other layer (by reading):** the removal fans out (`AbyssSchemaWorker.kt:478`, `:536`). That is how a
  persistent `modifyEdge` deletes the ephemeral copy, and an `ephemeral` one deletes the persistent edge:
  `ai/flow/0. Issues/modifynode-crosses-layers-unguarded`.

Added 2026-12-22, against 0.37.5:

- **Batches (by reading):** a delete is a run boundary in `statementOrder`, so N same-key modifies in one
  chunk cost 2N round trips where one would do. This is the "known limit" left open in
  `batch-partition-node-and-edge-saves`, and `modifyEdge` is a caller that always hits it.
- **Concurrent readers (by reading):** the cache applies the adjacency remove and the add as two entry
  processor calls. A traversal between them sees a loaded index without the edge, so it doesn't fall back
  to the store, and the edge is missing from the result although the store never lost it. With `AddEdge`
  alone the entry is unchanged and `AdjacencyMutationProcessor` writes nothing.
- **Tags (by reading):** `tags` defaults to `emptySet()`, so a plain value edit deletes the row and
  re-inserts it untagged.

## Fix

Compute the new edge, then compare its `(from, to, type)` with the key the caller passed:

- Unchanged: emit `AddEdge` only.
- Moved: `RemoveEdge` + `AddEdge`, as today.
- A transform returning another class counts as moved, because its type differs.
- `transform(null)` gets no rule of its own. An earlier version said "emit `AddEdge` only, there's nothing to
  remove". That's wrong for a moved key: `readEdge` doesn't see ops staged in the same transaction, so
  `addEdge(A→B)` then `modifyEdge(A→B)` retargeting to `A→C` reads null, and without the `RemoveEdge` both
  edges are committed. Only the keys decide.

## Behaviour changes

- **Tags union instead of replace** (executed: delete+insert ends with 1 tag, upsert with 2). This matches
  `modifyNode`. **Accepted by cane 2026-12-22.** `modifyEdge` can no longer drop a tag on the same key; that
  takes an explicit `removeEdge` + `addEdge`.
- **`created_at` keeps its first value** instead of taking the new edge's (by reading the upsert).
- **The other layer's copy is left alone** on a same-key modify. The delete half of the gap 2 edge cases
  goes away; the promotion to disk stays.

## Tests

- Red first: a same-key `modifyEdge` through the real store must not issue a delete, and must keep the
  row's tags as a union. Add one that fails on today's shape by assertion.
- Retargets keep working: `GraphTest` "modifyEdge retargets toId" and "retargets fromId", and the old key
  is gone. `transform` returning another edge class still removes the old key.
- Guard: force the moved branch for a same-key modify, and the new test must go red.
- `GraphTest` "replacement AddEdge carries the given tags" asserts through `FakeStore`, so it stays green
  under either shape and doesn't guard this.
- Before and after through the real store: same-key modify, and a retarget, which must not get slower.

## Red run (2026-12-22, verified by execution)

Tests written, production code unchanged. `ModifyEdgeSameKeyTest` (abyss-graph) covers the cache and the other
layer. `ModifyEdgeSameKeyStoreTest` (abyss-store-yugabyte, which now has a test-only dependency on abyss-graph)
runs `modifyEdge` down to the real store's SQL. "Trial fix" is the key comparison above in both buffers, applied
to a scratch copy.

| case | today | trial fix |
|---|---|---|
| reader between the writer's cache mutations, 3 targets | `[b,c,d] [b,d] [b,d] [b,c,d]` (red) | always `[b,c,d]` |
| `ephemeral { modifyEdge }` on a persistent edge | row deleted from the persistent store (red) | kept |
| 7 same-key modifies in one chunk | 14 rounds (red) | 1 |
| 1 same-key modify in a transaction | 2 rounds (red) | 1 |
| value edit, no tags given, edge tagged `seed` | `[]` (red) | `[seed]` |
| same, `tags = {extra}` | `[extra]` (red) | `[seed, extra]` |
| add then retarget in one transaction | green | green |
| transform returns another edge class | green | green |
| retarget through the real store | green, 2 rounds | green, 2 rounds |

Guards checked on the scratch copy: the old "null read → `AddEdge` only" rule turns add-then-retarget red
(`[c,d,e]`, both edges committed), and a comparison that ignores the type turns the class change red.

Cost through the graph and the real store (`-Pperf`, dev YB, median of 5 rounds after a warm-up, then the
median of 3 runs per tree, interleaved):

| shape | today | trial fix |
|---|---|---|
| same-key modify, batched, 1,001 edges | 2,846 ms, 352 ops/s | **461 ms, 2,170 ops/s (6.2x)** |
| same-key modify, 301 transactions | 1,434 ms, 210 ops/s | **941 ms, 320 ops/s (1.5x)** |
| retarget, batched, 1,001 edges (control) | 2,908 ms | 2,909 ms |

Full `./gradlew build` on the scratch copy with the trial fix: 576 tests, 0 failed.

## Implemented (2026-12-22)

`EdgeLike.hasKey(from, to, type)` in `AbyssGraphSchema.kt`, used by both buffers: `RemoveEdge` is staged only
when the transform moved the key. Full `./gradlew build` on `dev`: 576 tests, 0 failed.

Tag union isn't a new rule: tag writes have been additive by design since `94b63b0` (2026-07-20). The delete in
`modifyEdge` was bypassing it. `ai-scripts/TransactionTagsPlan.md` still describes the earlier full replace.
