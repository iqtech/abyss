# Impl plan: one merge write per shard on cold preload (1.39)

## Correction to the agreed fix

Step 4 assumed `IMap.putIfAbsentAsync`. Verified by reading `hazelcast-5.6.0-sources.jar`: it does not
exist (only `getAsync`, `putAsync`, `setAsync`, `removeAsync`, `putAllAsync`, `setAllAsync`, `submitToKey`).
Replacement, same semantics, no new type: the blocking `putIfAbsent` calls run concurrently as `async` on
`Dispatchers.IO` (bounded by its 64-thread cap). A put-if-absent EntryProcessor would be non-blocking but
needs another Compact type carrying a generic edge value; not worth it while the IO pool keeps up.

## Changes

1. `AdjacencyMutationProcessor.kt`: `AdjacencyBulkAddProcessor(entries: Set<AdjacencyEntry>)`.
   `process()`: `current + entries`, `setValue` only on change, keep `loaded`.
2. `AdjacencyMutationProcessorSerializer.kt`: `AdjacencyBulkAddProcessorSerializer`, type name
   `AdjacencyBulkAddProcessor`, `writeArrayOfCompact("entries")` like `AdjacencyValueSerializer`.
   Registered in `AbyssGraphSchema` next to the other two.
3. `AdjacencyIndex.addAllAsync(owner, direction, entries: Collection<AdjacencyEntry>)`.
   `ShardedAdjacencyIndex`: `groupBy { shardIndexOf(it.neighborId, shardCount) }`, one `submitToKey` per
   group, `CompletableFuture.allOf`.
4. `AbyssSchemaWorker.preloadOut/In`: concurrent `edgesMap.putIfAbsent` (awaitAll), then one
   `addAllAsync`, then `markLoadedAsync`. Edges before index, as today per edge.

## Tests

- Red first, `AdjacencyPreloadPerformanceTest` (`-Pperf`): cold warm through `g.outEdges` on a fresh schema
  at n = 10k and 40k after a warm-up run; assert t(40k)/t(10k) < 8. Quadratic ≈ 16, linear ≈ 4.
- `AdjacencyBulkAddProcessor` merges into an existing loaded shard: union, `loaded` kept (a replace drops
  the concurrent write-path entry, which is what this guards).
- Serde round trip in `AdjacencyMutationProcessorSerdeTest`.
- Guard removal: replace-instead-of-merge → processor test red; per-entry preload restored → perf red.
- Full suite.
