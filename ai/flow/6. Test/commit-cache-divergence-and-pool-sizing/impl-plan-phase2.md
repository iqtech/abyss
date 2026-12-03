# Impl plan, phase #2: repair the cache when an update fails after the store commit

Issue: `issue.md` (this folder), finding #2. Date: 2026-12-03, on 0.37.3 + phase #1 (`77ea653`).

## Decisions in force

- **Repair, never return Left after a commit** (agreed). The store has the write, so a Left misreports the
  outcome, and a retry re-runs `modifyNode`'s read-modify-write.
- **What repair means: make the cache defer to the store again**, using primitives that already exist.
  No new interface methods. [read]
  - Node value: `nodesMap.removeAsync(id)`. The next `readNode`/`nodeExists` misses and falls back to
    `loadAndCacheNode`, which reads the persistent store and then the ephemeral store (:180, :186, :696).
  - Edge value: `edgesMap.removeAsync(edgeKey)`. `readEdge`/`edgeExists` fall back to `loadAndCacheEdge`
    (:183, :737).
  - Index: `adjacency.dropAsync(owner)` clears both directions' entries and the `loaded` flag
    (`ShardedAdjacencyIndex.kt:105`). `readIfLoaded` then returns null, so the worker preloads that side
    from the store (`AdjacencyIndex.kt:40`). A drop, not a bare "unmark": a failed `RemoveEdge` leaves an
    extra entry, and preload only merges (`addAllAsync`), so it would never remove that entry. Clearing
    first makes the reload exact.
- **Granularity: per op, not per transaction.** `applyToCacheAsync` already returns each op's stages
  (:658). Each op's stages are combined with `CompletableFuture.allOf`, which completes only after every
  stage has settled. If any of them failed, that op's keys are repaired:

  | Op | Repair |
  |---|---|
  | `AddNode` (persistent or TTL) | `nodesMap.removeAsync(id)` |
  | `RemoveNode` | `nodesMap.removeAsync(id)` + `adjacency.dropAsync(id)` |
  | `AddEdge`, non-TTL | `edgesMap.removeAsync(key)` + `dropAsync(fromId)` + `dropAsync(toId)` |
  | `AddEdge`, TTL | nothing (no cache stages; TTL edges are store-only, TODO 1.27) |
  | `RemoveEdge` | `edgesMap.removeAsync(key)` + `dropAsync(fromId)` + `dropAsync(toId)` |

  Repairing only the failed ops keeps a single failure in a 10k-op `batchTransaction` from forcing a
  reload of everything.
- **Both modes use one path.** `populateCache` builds the per-op `allOf(...).handle { ... repair ... }`
  chain:
  - Sync mode awaits the chain, repair included. It already runs inside phase #1's `NonCancellable`, so
    a cancelled caller can't skip the repair.
  - Fire-and-forget (`asyncCachePopulation`) only attaches it. The repair runs on the callback, so no
    thread is pinned.
  - One `log.warn` per `populateCache` call, with the failed op count and the first cause; no log line
    per op.
- **Only where a store can supply the reload.** [read]
  - Persistent ops are repaired only when `persistentStore != null`.
  - TTL node ops are always repaired: `ephemeralStore` always exists, and the Hazelcast-backed one uses
    its own maps, not `nodesMap`.
  - In cache-only mode (no `persistentStore`), evicting would delete the only copy. `edgesMap` and the
    index are even guarded against eviction there (`requireNoEviction`, TODO 1.29). So there's no repair,
    just `log.error`. See Q1.
- **Who else depends on these keys:**
  - `allNodeIds` scans `nodesMap.keys` (:198). An evicted node drops out of it until it's read again.
    That's already true for normal eviction on `nodesMap` (eviction is allowed there), so the repair
    doesn't change the contract.
  - `count`/`cachedOutScan` (TODO 4.14 completeness check) returns null on a dropped side, which leads
    to a preload, the same as a cold side.
  - `cascadeEdgeRemovals` reads through `outAt`/`inAt`, so a dropped side preloads; a store read
    failure there is already a Left in `preCommit` (TODO 1.38).
  - `nodeTypeTag`: preload rebuilds tags from `StoredEdge.neighborType`, the same as a cold start.
  - `scanNodeIds`, `scanEdgeIds` and `scanPersistentNodes` read the stores, not the cache: unaffected.
- **Known limits, marked with a `ponytail:` comment:**
  - If Hazelcast itself is down, the repair fails too. That gets one `log.error` naming the keys left
    stale; nothing retries it.
  - A preload of the same owner/direction that read the store *before* the commit and finishes *after*
    the drop marks the side loaded without the new edge. It needs a cache failure and an overlapping cold
    read of the same node at the same time; this is the same preload-vs-write window that exists today
    for `RemoveNode`'s drop.
  - A drop on a supernode means the next read reloads its full degree from the store. Rare path.
- **Out of scope:** the delete fanout to the other store (its own warn, unchanged), #3 and #4.

## Answers (2026-12-03)

- **Q1: Left** (cane). The rule: any failed op that can't be repaired (a persistent-kind op with no
  `persistentStore`) makes `populateCache` return `Left(AbyssError.Unexpected(cause))`, in all three
  commit paths. A TTL `AddNode` is always repairable, because it falls back to the ephemeral store. In
  fire-and-forget mode `populateCache` returns before the writes settle, so it can't return Left: the
  failure is logged with `log.error`. That's a limit, and it gets a `ponytail:` comment.
- **Q2: no seam needed** (spike, verified by execution). A throwing `MapInterceptor` on `graphTestHz`
  fails all four paths: `setAsync` (boom-put), `removeAsync` (boom-remove), the `submitToKey` add
  (boom-put) and `dropAsync` (boom-remove). Entry processors go through the interceptor. Interceptors see
  only values, not keys, so the one-shot fault matches on value content (node name, adjacency entry
  neighbor).

## Open questions (as asked)

- **Q1, cache-only mode.** With `persistentStore == null`, the cache write *is* the commit, and a failure
  today is a `log.warn` while `transaction` returns Right: silent data loss. My proposal: in that mode a
  failed `populateCache` in `transaction`/`batchTransaction` returns `Left(AbyssError.Unexpected)`. It's
  the honest answer, since nothing else has committed. Part of the op list may have been applied; that's
  the same partial-apply semantics the cache always had. Alternative: leave it as it is, as a separate
  issue.
- **Q2, the fault seam for the index** (decided by the step 0 spike). If a Hazelcast `MapInterceptor`
  also fires inside entry processors (`submitToKey`), every probe runs on production wiring with no main
  code change. If it doesn't, the index probes need a way to inject a failing `AdjacencyIndex`. My
  proposal: an `internal` constructor parameter `adjacencyIndex: AdjacencyIndex? = null` on the worker,
  which fits the pluggable-engine direction (TODO 1.26) rather than being a test-only hack.

## Files

| File | Change |
|---|---|
| `abyss-graph/src/test/.../TestStores.kt` (new) | `BlockingCommitStore`/`BlockingCommitEphemeralStore` move here from `CancelDuringCommitTest` as `internal`, so both tests share them (the gate stays unarmed for phase #2) |
| `abyss-graph/src/test/.../CacheRepairTest.kt` (new) | One-shot fault injection, probes R1-R6 |
| `abyss-graph/src/main/.../AbyssSchemaWorker.kt` | `populateCache` per-op `allOf().handle`; `repairAsync(op)`; cache-only branch per Q1 |
| `abyss-graph/src/main/.../AbyssSchemaWorker.kt` + `AbyssGraphSchema.kt` | Only if the spike fails: the `adjacencyIndex` seam (Q2) |

## Steps

0. **Spike: interceptor semantics** (in a scratch test, not committed). On `graphTestHz`, register a
   `MapInterceptor` that throws on `interceptPut`/`interceptRemove`, then check, by running them,
   whether these fail:
   - (a) `IMap.setAsync`;
   - (b) `IMap.removeAsync`;
   - (c) `submitToKey` with `AdjacencyMutationProcessor` calling `entry.setValue`.

   Record the result in changelog.md. Its answer settles Q2.
1. **Red: `CacheRepairTest`.** The fault is a one-shot interceptor (or the Q2 seam), armed for one key
   and disarmed after its first throw, so the repair's own write succeeds. Setup: the same five nodes
   a-e with a>b and a>d, and a's out side loaded. Each probe first asserts the store holds the write,
   then asserts the user-visible read:
   - R1: `modifyNode(b)` to b2 with the `nodesMap` put failing. `g.node(b)` must return b2.
     Before the fix: stale b.
   - R2: `removeNode(e)` with the `nodesMap` remove failing. `g.node(e)` must be absent.
     Before the fix: e comes back from the cache.
   - R3: `addEdge(a>c)` with the index add failing on a's OUT side. `g.outEdges(a)` must be
     {a-b, a-c, a-d}. Before the fix: a-c missing.
   - R4: `removeEdge(a>d)` with the index remove failing. `g.outEdges(a)` must be {a-b}.
     Before the fix: the a-d entry stays, and the read either lists it or heals it from the cache
     depending on the value path. Record what actually happens.
   - R5: R1 with `asyncCachePopulation = true`. Poll `g.node(b)` until it returns b2, timing out after
     5 s. Before the fix: it stays b for the whole timeout.
   - R6: cache-only mode (no `persistentStore`), `addNode` with the put failing:
     - if Q1 = Left: `transaction` returns Left;
     - if Q1 = unchanged: nothing is evicted, and the log shows `log.error`.

   Run. Record each red message in changelog.md.
2. **Fix** in `AbyssSchemaWorker`:
   - `populateCache` builds `ops.map { op -> allOf(applyToCacheAsync(op, nodeTags)).handle { _, ex -> ex?.let { op } } }`,
     collects the failed ops, and calls `repairAsync` for them when a store can supply the reload.
   - Sync mode awaits the chain; async attaches it.
   - `repairAsync(op)` implements the table above.
   - Q1 branch for cache-only mode.
   - `ponytail:` comment with the three limits above.

   Run the probes: green.
3. **Mutation checks**, each run separately and then reverted:
   - A: `repairAsync` does nothing. Expect red on R1-R5.
   - B: drop the `dropAsync` calls from repair. Expect red on R3 and R4 only.
   - C: replace `allOf` with only the op's first stage. Expect red on R3 (the edge value succeeded,
     the index failed).
   - D: repair even in cache-only mode. Expect red on R6.
4. **Full suite:** `./gradlew build` (YB container up). Report the counts.
5. **Record and commit:** changelog.md line with the spike result, the red messages, the mutation results
   and the counts; then a green rollback-point commit on `dev`.
