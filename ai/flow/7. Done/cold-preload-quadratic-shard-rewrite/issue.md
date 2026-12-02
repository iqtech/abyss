# Cold-cache adjacency preload is O(degree²)

Created: 2026-12-02

TODO 1.39.

## Symptom

On a cold Hazelcast cache, abyss preloads a node's adjacency index one entry at a time, and every entry
rewrites its whole shard on a single partition thread. Cost grows with the square of the degree. ops'
`alarms:active` anchor (~107k edges) takes ~25 min after a full ops cluster restart, while the store query
behind it takes 0.4 s. Ops resync cannot finish its PAUSE phase in that state.

## Cause (verified by reading source)

- `preloadOut` / `preloadIn` (`AbyssSchemaWorker.kt`) await one `adjacency.addAsync` per loaded edge,
  sequentially.
- `ShardedAdjacencyIndex.addAsync` is a `submitToKey(AdjacencyMutationProcessor(Add))` on the entry's shard.
  `process()` deserializes the shard's whole `Set`, copies it (`current + entry`), and serializes it back.
- With 16 shards the i-th add rewrites ~i/16 entries: ~N²/32 entry copies in total, ~3.6·10⁸ at 107k.
- Second, linear cost: each edge also does a blocking `edgesMap.putIfAbsent`, sequentially. At ~1 ms RTT
  that is ~107 s for 107k edges, and it becomes the floor once the quadratic part is gone.

## Measurement (verified by execution)

Index-level probe, embedded single member, no network, per-entry awaited `addAsync` (preloadOut's shape):

| n | time | µs/entry |
|---|---|---|
| 8k | 2.2 s | 280 |
| 16k | 5.0 s | 312 |
| 32k | 17.5 s | 547 |
| 64k | 68.4 s | 1069 |

32k → 64k = 3.9×: quadratic. Extrapolated 107k ≈ 190 s locally; the ops gap (~8×) is plausibly network
RTT plus the backup replica re-running each processor (inference, not measured).

## Proposed fix (agreed 2026-12-02: both parts together)

1. `AdjacencyIndex.addAllAsync(owner, direction, entries)`: group by `shardIndexOf`, one `submitToKey` per
   non-empty shard, fired together, awaited with `allOf`. `markLoadedAsync` still runs after, so the
   "loaded only after every add landed" rule (1.35/1.38) holds.
2. The bulk processor merges (`current + entries`) and keeps `loaded`. A plain `putAll` would clobber a
   write-path `Add` landing between `loadEdges` and the shard write: a loaded index silently missing an
   edge. The concurrent-`Remove` resurrection race is 1.36, pre-existing, unchanged by this.
3. New Compact type (`AdjacencyBulkAddProcessor`), not a new `kind` in `AdjacencyMutationProcessorSerializer`:
   its `read()` decodes unknown kinds as `Remove`, so an older member in a rolling deploy would misread it.
4. `edgesMap.putIfAbsent` → fire every `putIfAbsentAsync`, await together. Same semantics; `putAll` would
   overwrite newer cached values.

Guard: `-Pperf` scaling ratio t(2n)/t(n) through a real cold warm, asserted < 2.5 (pre-fix ≈ 3.9).
