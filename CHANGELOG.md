## [0.37.6] - 2026-12-23

- `modifyEdge` deletes the old edge only when the transform moves its key (from, to, type). On the same key it used to delete and re-add: `created_at` and tags were reset, `ephemeral { modifyEdge }` deleted the persistent edge, and a concurrent traversal could miss the edge between the two cache writes. Batched same-key modifies now group into one statement: 1,001 edges 2,846 → 450 ms (352 → 2,226 ops/s). A batched retarget still costs two round trips per edge
- **Behaviour change:** tags passed to a same-key `modifyEdge` are added to the edge's existing tags instead of replacing them. To drop a tag, use `removeEdge` + `addEdge`
- `ysql-schema.sql` documents the `node_history` cleanup to run after adding `@WithHistory` to an existing type, or before putting it back on one that had it: leftover rows make a save of a re-created id fail with a duplicate key

## [0.37.5] - 2026-12-07

- Store scans (`scanNodesOfType`, `scanNodeIds`, `scanEdgeIds`) read one `SERIALIZABLE READ ONLY DEFERRABLE` snapshot. Before, a scan crossing tablets under concurrent writes either silently returned duplicate rows from mixed snapshots (`scanNodesOfType`: 80,001 rows for 60,001) or failed with `Restart read required`. The read takes no locks, and each scan (each fan-out worker) waits out `max_clock_skew_usec` once, ~500 ms by default. The fan-out and tag scans now stream (`fetchSize` honoured) instead of pulling whole ranges into memory
- `batchTransaction` groups node and edge saves by statement within each run of saves: the ingest shape of one node save plus one edge save per event goes from one round trip per op to one per statement, 501 → 8,030 ops/s (16.0x) on 10,006 ops. Other shapes are unchanged

## [0.37.4] - 2026-12-03

- A commit whose caller is cancelled still populates the cache (`withContext(NonCancellable)`); a cache write that fails after the store commit is repaired by eviction plus an adjacency drop (Left in cache-only mode)
- YSQL JDBC runs on `Dispatchers.IO.limitedParallelism(poolSize)` instead of the shared IO: peak connections at pool 100 went 64 → 100, contended p99 90 → 64 ms, Hazelcast-side background load 2,098 → 12,447 it/s
- New hooks: `create(..., configure = { HikariConfig })`, `YsqlStoreMetrics.call(op, queuedNanos, runNanos, failed)`, and the `AbyssMetrics` write-path events (commit, cachePopulation, cacheRepair, deleteFanoutFailed, batchPartiallyCommitted); no measurable commit cost. Pool sizing guide in `ai-scripts/PoolScaling.md`

## [0.37.3] - 2026-12-02

- Cold-cache adjacency preload is linear in degree, no longer quadratic: one merge write per shard (new `AdjacencyBulkAddProcessor` Compact type) instead of one shard rewrite per edge, and the edge-cache `putIfAbsent` calls run concurrently. 107k-edge cold warm 215 s → 3.7 s on one embedded member (`docs/performance.md`)
- BFS `paths()` emits each natural terminal once: no more shorter incomplete paths or duplicates (481 of 36,000 oracle fuzz cases → 0)

## [0.37.2] - 2026-11-19

- New typed chain walk `walkOut<E>(maxLength, includeEphemeral)` / `walkIn<E>(maxLength)` (raw: `walkChain(edgeType, direction, ...)`): streams a degree-1 chain from one origin, 1.01 map ops/link vs `paths()` 3.00, no edge-value reads; a fork or cycle throws `IllegalStateException` after every node before it has been emitted

## [0.37.1] - 2026-11-05

- New `AbyssGraphSchema.history<N>(id, from = 1, limit = Int.MAX_VALUE)`: the committed versions of a `@WithHistory` node, ascending, as `Either<AbyssError, Flow<NodeVersion<N>>>`, read straight from the persistent store (no cache). One single-tablet PK range scan, streamed; an early stop releases the connection. Store seam: `AbyssStoreLike.loadNodeHistory`, default `Left(ScanUnsupported)`
- New `AbyssError.InvalidArgument` (history's `from < 1`, `limit <= 0`). An exhaustive `when` over `AbyssError` needs a new branch

## [0.37.0] - 2026-11-02

- **Breaking, schema first:** every node upsert now increments the new `nodes.version` column, so this store fails all node writes until `ALTER TABLE abyss.nodes ADD COLUMN version BIGINT NOT NULL DEFAULT 1` has run. Apply it, plus the `node_history` DDL from `ysql-schema.sql`, before rolling out. Rows created earlier read as version 1
- New `@WithHistory` on a node class: every committed state goes to `abyss.node_history`, in the same statement as the upsert, on both commit paths. History records the persistent layer only and is deleted with the node. A `@WithHistory` type with no persistent store fails at construction. Removing the annotation and adding it back on one class is a wrong idea: a re-created id collides with its old rows
- Node delete cascades through one batchable statement. A delete of a type outside the module cascades too
- `commitYsqlBatched` groups by bound statement and partitions each run of node saves by statement, keeping per-row order
- Commits retry 40001/40P01 aborts, up to 3 attempts on both commit paths
- Fix a batched upsert failing its whole chunk when two saves of one key shared a rewritten block
- Perf, real store (`NodeHistoryCostTest`, vs `1609f34`): plain batched +5.3%, plain delete +5.7%, plain single none measurable; history batched 19–22% under plain, history single +6 to +12%; the statement partition is worth 8.2× on mixed batches
- Known: `modifyNode` crosses layers unguarded, so a persistent `modifyNode` on an ephemeral id writes it to `nodes` and `node_history` (`ai/flow/0. Issues/modifynode-crosses-layers-unguarded`)

## [0.36.0] - 2026-10-26

- Store read failures now surface as the new `AbyssError.StoreUnavailable(error)` instead of reading as "absent" (TODO 1.38). Every self-heal read collapsed a store `Left` to null: on a cache miss with the store failing, `nodeExists` returned `Right(false)`, `node`/`edge` returned `NodeNotFound`/`EdgeNotFound`, traversals returned truncated results, and `existingNodeIds` dropped ids. Any `Left` on either store side (persistent or ephemeral) fails the read
- **Breaking:** `AbyssError` gains a variant, so an exhaustive `when` without `else` no longer compiles. `Flow` reads (`outEdges`, `inEdges`) and the `NodeIdEngine` methods throw the new public `StoreUnavailableException` on collect (carries the driver exception as cause); every `Either`-returning method returns `Left(StoreUnavailable)`
- **Behaviour change vs 0.35.1:** a failed adjacency preload is no longer "served partial, retried on next read" — the read fails; the node is still not marked loaded and the next read retries
- Fix `modifyNode`/`modifyEdge` overwriting the stored value when the store was down: the failed read became `transform(null)`. Now `Left`, nothing committed
- Fix node delete with a cold index and the store down committing an empty cascade and leaving the node's edges dangling. Cascade, integrity check and edge-endpoint tag reads now run before the store commit; a failed read commits nothing, and nothing after the commit reads the store
- Default `loadNodes` (both store interfaces) returns the first `Left` instead of dropping the failed id
- Perf: no measurable change across 9 `-Pperf` suites vs `cc1ff4e`; `docs/performance.md` re-measured at `29d746d` (`outEdges` 1.3–2.3× faster than the previous edition's `c0a80b9`; an `inEdges` regression since `c0a80b9` recorded as TODO 2.36)
- Recorded: TODO 2.35 metrics callback plan (`ai-scripts/MetricsCallbackPlan.md`)

## [0.35.2] - 2026-10-06

- New `AbyssGraphSchema.scanPersistentNodes<N>(): Either<AbyssError, Flow<N>>` (TODO 1.33): streams every persistent node of exactly class `N` as whole values from the store's type index (`idx_nodes_type`, until now written on every upsert and read by nothing). Persistent only, exact class only, no cache read or write-through
- New store seam `AbyssStoreLike.scanNodesOfType(type)` returning `Either`; the default is `Left(ScanUnsupported)`, not an empty flow, so a store without the capability cannot pass for "no rows". New `AbyssError.ScanUnsupported`, also returned when no `persistentStore` is configured
- `YugabytePersistentStore` streams the scan with autocommit off + `fetchSize` (0.2 MB held vs 58.9 MB materialized for 129,800 rows); one transaction and one pooled connection for as long as the flow is collected
- TODO 1.37 recorded: 1.23's YSQL id scans materialize each result set (`fetchSize` without autocommit off)

## [0.35.1] - 2026-09-28

- Fix traversals and `outEdges`/`inEdges` under-reporting after a cold start: one write to a node made its adjacency index non-empty and the store was never consulted again (1 of 11 edges returned). New per-(node, direction) `loaded` flag on adjacency shard 0, set only after a successful preload; rides the existing read `getAll` (warm hop still one op, cold preload +1 `submitToKey`)
- Fix node delete leaving orphan edge rows in the store when the node's index was partial; `RemoveNode` now also drops the node's adjacency (entries, empty shards, flag), cross-schema included
- A failed store preload no longer poses as complete: served partial, retried on next read
- Zero-degree nodes hit the store once per cluster lifetime instead of on every read
- TODO 1.36 recorded: preload-vs-remove race can resurrect a removed index entry

## [0.35.0] - 2026-09-23

- Iterative DFS `paths()` (TODO 1.34): explicit frame stack with backtracking replaces the recursion — fixes lost paths when an already-expanded sibling blocked a route (a→b, a→c, c→b dropped a-c-b), O(depth²) heap (OOM at ~5k links), and a swallowed `StackOverflowError` that hung the walk at ~3k+ links
- Fix edge loss under store-backed cache eviction: `resolveEdges` now heals evicted values from the store (key-only `flushHopEdges`/`collectSubgraph`/`exhaustReachable` returned 7 of 10), and `pathTo` searches on index hops, resolving values only for the returned path — it previously returned a detour or `null`
- Fix typed traversal (`outgoing<E> { pred }`) and `outEdges` dropping evicted edges: checked partition scan against the authoritative adjacency index count, index path on mismatch (TODO 4.14)
- Fix node delete leaving evicted edges in the store and index: cascade now reads keys from the adjacency index (TODO 4.14)
- Fix read-back `EdgeKey`/`AdjacencyKey` routing to the wrong partition: they now refuse to route (`@ReadBackKeyApi`); `HazelcastEphemeralStore` stamps its partition key explicitly; the cluster co-location test no longer passes regardless of placement
- Fix `HeterogeneousSchemaGraph` default adjacency map name — containers with different `edgesMapName` shared one index; now `"$edgesMapName-adjacency"`
- Performance (TODO 4.14): one adjacency read per hop (3-hop 1.46–2.01× faster), cache-only `outEdges` as one partition scan (1.19–1.32× faster than `df76b70`), `HexFormat` `NodeId.toString`
- New API: `crossEdgeExists` on schema containers and batched `existingNodeIds(ids): Set<ID>` on `AbyssEngineLike` (TODO 2.33)
- Benchmarks: ring perf suites seeded through transactions and every timed result asserted (they measured empty work); results moved to `docs/performance.md`, re-measured

## [0.34.0] - 2026-09-14

- Batched node loading (TODO 2.30): new `NodeIdEngine.nodesAt` and `AbyssStoreLike`/`AbyssEphemeralStoreLike.loadNodes` (both with defaults, no implementor breaks); `AbyssSchemaWorker` resolves node sets with one `IMap.getAll` plus one batched store heal, `YugabytePersistentStore` with `WHERE id = ANY(?)` — `flushFrontierNodes`, `filterFrontierByNode`, `collectSubgraph`, `exhaustReachable`, `paths` origin and `pathTo` converted (`flushFrontierNodes` 300 round trips → 3)
- Windowed node resolution in `addNodeHop` and BFS `paths()` (TODO 4.12): one `nodesAt` per 128 neighbours instead of a sequential `nodeAt` per hop (supernode of 300: ~1.5 s → 28 ms, ~300 round trips → 4–5)
- Fix BFS `paths()` emitting duplicate paths when two edges from one node reach the same neighbour (e.g. `a→b` + `b→a` under `BOTH`) — `bfsLoop` lacked `dfsLoop`'s per-expansion `seen` gate, contradicting the README path-uniqueness contract
- Order row locks deterministically in `commitYsql` to eliminate the concurrent-transaction deadlock class (TODO 1.32)
- Use the YugabyteDB smart driver for cluster-aware YSQL connection load balancing (TODO 1.31)

## [0.33.2] - 2026-08-28

- Include the actual `AbyssError`/exception (message + full stack trace via cause) in persistence-layer failure logs (`AbyssSchemaWorker.transaction`/`batchTransaction`/`ephemeral` and their delete-fanout warns) — previously logged only static `[nodes=..., edges=...]` context, dropping the real failure reason
- Revert `nodesOf<N>()`/`nodesOf(vararg types)` (TODO 2.29, soft-deleted): `paths()`'s visited set is per-branch, not global, so the flatten had no cross-branch dedup and double/multi-emitted any node reachable via more than one branch

## [0.33.1] - 2026-08-17

- Fix consistency-audit findings 1-3 (TODO 1.29): mixed-store cold-read fallback bug (`.getOrNull()` on `Either<Error, Pair<T?, Duration?>>` masked a genuine persistent-store miss, blocking ephemeral-store fallback), batch-transaction cache staleness after a partial chunk failure (cache is now synced for whatever chunks actually committed, via new `AbyssError.BatchPartiallyCommitted`), and index-always-alive self-heal gaps (client-mode eviction guard was silently inert; cache-only mode could drop evicted edges with no error) — new `evictionVerifiedExternally` escape hatch for client connections that can't self-verify. Item 4 (integrity-check TOCTOU) investigated and parked as TODO 2.28 — no viable low-risk fix found yet on Hazelcast community edition.
- Make `HazelcastEphemeralStore.transaction()` atomic via real Hazelcast `TransactionContext`/`TransactionalMap`, replacing the old plain `IMap.set`/`remove` loop that left partial writes on failure (TODO 2.27)
- Make Maven publication signing conditional on a signing key being present, so `publishToMavenLocal` works unsigned instead of requiring a GPG signatory for a purely local publish

## [0.33.0] - 2026-07-27

- Hide raw traversal primitives (`addHop`, `addNodeHop`, `filterFrontierBy*`) behind a new `TraversalScope<ID>` facade (TODO 1.28) — every DSL block (`from`, `checkReaches`, `pathTo`, `exhaustReachable`, `detectCycle`, `hasTraversal`) now receives `TraversalScope<ID>` instead of the raw `TraversalBuilderLike<ID>`, so only the typed sugar in `Extensions.kt` can reach the primitives; removes the now-dead `@DslMarker`/`TraversalDsl` annotation

## [0.32.3] - 2026-07-27

- Add `Flow<Path>.toSubgraph()` extension merging a stream of `Path`s into one `Subgraph`, deduping nodes by `id` and edges by the same `(fromId, toId, type)` key `ensureSubgraph` already uses

## [0.32.2] - 2026-07-24

- Add `from(nodeIds: Set<ID>, block)` traversal DSL entry point (TODO 2.26) alongside the existing single-id `from`, seeding a multi-node frontier directly — wiring over `TraversalBuilder`'s already-multi-node-capable frontier, no new machinery

## [0.32.1] - 2026-07-20

- Make tag writes additive instead of full-replace (follow-up to TODO 1.24): YSQL upserts now union tags via `ARRAY(SELECT DISTINCT UNNEST(...))` against the existing row instead of overwriting with `EXCLUDED.tags`; YCQL switches from `INSERT` to `UPDATE ... USING TTL ... SET tags = tags + ?` for the same semantics, both within the same single write statement (no extra read, no second op/path)
- Fix YCQL `tags` column from `LIST<TEXT>` to `SET<TEXT>` so repeated appends dedupe at the DB level instead of accumulating duplicates; tag removal remains an intentional non-goal, done operationally via `cqlsh`/`ysqlsh` when needed

## [0.32.0] - 2026-07-20

- Move `tags` off `NodeLike`/`EdgeLike` domain objects entirely (TODO 1.24): `addNode`/`addEdge`/`modifyNode`/`modifyEdge`/`addCrossEdge` now take an explicit `tags: Set<String> = emptySet()` parameter, threaded through `Op`/`NodeOp`/`CrossSchemaOp` to the store's `saveNode`/`saveEdge` the same way `ttl` already flows — tags are store/table-level metadata (backed by the existing GIN-indexed YSQL column and YCQL column) rather than a caller-set domain property; `modifyNode`/`modifyEdge` fully replace tags on write, no read-modify-merge

## [0.31.3] - 2026-07-20

- Widen `container.transaction { }` on `HeterogeneousSchemaGraph`/`HomogeneousSchemaGraph` into a multi-schema transaction: `on(schema)` now stages `addNode`/`addEdge`/`removeNode`/`removeEdge`/`modifyNode`/`modifyEdge` against any schema registered on the container, committed atomically alongside `addCrossEdge`/`removeCrossEdge` in the same `worker.transaction` call. Source-compatible with every existing cross-edge-only call site; also fixes `HeterogeneousSchemaGraph`'s `allowCrossSchemaEdges` gate to only apply when the transaction actually contains cross edges

## [0.31.2] - 2026-07-17

- Stop `preloadOut`/`preloadIn` from re-hitting the persistent store on every warm-cache `outAt`/`inAt` call (TODO 1.22): `adjacencyRead` now checks the already-cached adjacency shards first and only falls through to the store when that comes back empty, instead of preloading unconditionally on every call; measured 500 store hits down to 1 on a repeated warm-node read (`AdjacencyPreloadPerformanceTest`, `-Pperf`)
- Move `hazelcast.yaml` from `abyss-graph`'s shipped `main/resources` into `test/resources` — it was only ever consumed by tests, not by any main-source code path, so it no longer risks becoming a consuming app's default Hazelcast config via classpath auto-discovery

## [0.31.1] - 2026-07-16

- Add `batchTransaction { }` (TODO 1.21): chunked JDBC `addBatch`/`executeBatch` commits (default `batchSize` 1000, one DB transaction per chunk) for bulk YSQL loads, replacing one `executeUpdate()` per op so million-op loads don't pay sequential round-trips inside a single ever-growing distributed transaction; cascade expansion and integrity checks still run once over the full op list before chunking
- Parallelize `pathTo`'s per-level frontier fan-out and per-entry neighbor resolution with `coroutineScope`/`async`/`awaitAll` (sharing the existing hop dispatcher), fixing sequential `nodeAt` round trips per frontier node and per supernode neighbor; measured ~19.5x and ~21x speedups respectively (`PathToPerformanceTest`, `-Pperf`)

## [0.31.0] - 2026-07-15

- First release published to Maven Central

## [0.30.2] - 2026-07-09

- Add traversal DSL `collectEdges<E>()` (mirrors `collectNodes<N>()`, narrows with any later frontier filter) and `pathTo(targetId, block)` (fewest-hops path to a target, sibling to `reaches`/`checkReaches`; TODO 2.22/2.23); wire the already-declared `edgesAdjacencyMapName` container parameter through to `AbyssSchemaWorker` on `SingleSchemaGraph`/`HomogeneousSchemaGraph`/`HeterogeneousSchemaGraph` (previously silently ignored); add `MultiMemberClusterTest` (gated behind `-Pcluster`) validating `PartitionAware` co-location and partition-scoped reads against a real 3-member Hazelcast cluster instead of the single-embedded-member setup every other test uses (TODO 2.1)

## [0.30.0] - 2026-07-07

- Make traversal hop-fanout parallelism a per-engine constructor parameter: `hopFanoutParallelism` (default 256) sits alongside `adjacencyShardCount` on `AbyssGraphSchema`/`SingleSchemaGraph`/`HomogeneousSchemaGraph`/`HeterogeneousSchemaGraph`, replacing `TraversalBuilder`'s static JVM-wide dispatcher with one owned per `NodeIdEngine` so different graphs in the same process can be tuned independently

## [0.29.0] - 2026-07-07

- Bound `TraversalBuilder`'s per-frontier-node coroutine fan-out behind one shared `Dispatchers.IO.limitedParallelism(256)` dispatcher so a single supernode-heavy traversal can no longer starve concurrent callers (TODO 2.19); replace `reverseEdgesMap`/`ReverseEdgeKey` with a sharded, `EntryProcessor`-backed adjacency index (`AdjacencyKey`/`AdjacencyEntry`/`AdjacencyValue`) giving `outAt`/`inAt` a real, batched-point-get index for untyped, incoming, and existence-only reads instead of an unindexed partition scan — measurably faster (3-hop traversal down from ~5ms to sub-millisecond); add `@TypeTag`/`TypeTagRegistry` (eager, collision-guarded) and `outgoingAny()`/`incomingAny()` DSL sugar for mixed-type hops (TODO 2.21)

## [0.28.1] - 2026-07-06

- Add a `@CrossSchemaEdge` annotation so cross-schema edges can be declared with real domain types instead of pre-built `NodeId`s, and route `addCrossEdge`/`removeCrossEdge` through the same `transaction{}`/`ephemeral{}` commit pipeline as ordinary node/edge ops (atomic, persisted, `@EdgeConstraint`-checked) instead of an independent store commit; fix `cascadeEdgeRemovals` leaving cross-schema edges dangling after their endpoint node is deleted (a `sameSchema()` filter wrongly excluded them, and is now deleted entirely as dead weight); and cache reflective `findAnnotation<SerialName>`/`<EdgeConstraint>`/`<CrossSchemaEdge>` lookups instead of re-running JVM reflection on every edge/node/hop, measurably speeding up typed traversal (3-hop median down 12-39% across adapters)

## [0.28.0] - 2026-07-05

- Add property-graph JSON export/import codec, fix `allNodeIds()` to scope by schema tag so per-schema export/import and `connectedComponents` no longer leak sibling schemas' data in `HomogeneousSchemaGraph`/`HeterogeneousSchemaGraph`, persist cross-schema edges through the configured `persistentStore`/`ephemeralStore` (previously cache-only), and fix cache-warmth-dependent correctness bugs from the durability audit: `cascadeEdgeRemovals` and `integrityError` (ordinary and cross-schema) now self-heal from the store instead of reading the Hazelcast cache directly, so a cold cache after a restart or partition eviction can no longer leave dangling edges or spuriously reject a valid write

## [0.27.0] - 2026-07-04

- Make `HomogeneousSchemaGraph` registry-free with 128-bit, headerless tags: widens schema tags from `Long` to a real 128-bit `SchemaTag` (fixing a dead, previously-broken `SchemaTagWidth.UUID` path) so a `Uuid` can be used directly as a per-tenant tag; replaces the registration-guard pattern with on-the-fly `forTag()` views; and drops the 1.15 header byte from its keys entirely (like `SingleSchemaGraph`), restoring clean 16/32-byte alignment for `Long`/`Uuid` tag+id combinations

## [0.26.0] - 2026-07-04

- Split `AbyssGraph` into `SingleSchemaGraph`/`HomogeneousSchemaGraph`/`HeterogeneousSchemaGraph` tiers (TODO 1.19): single-schema `NodeId`s drop the 1.15 header byte entirely via a new `HeaderlessKeyAdapter`, and `AbyssSchemaWorker` takes an injectable `SchemaResolution` strategy so each tier resolves its `EdgeAdapter` differently (fixed adapter / one descriptor computed once / today's per-key derivation) while sharing the same untyped engine

## [0.25.0] - 2026-07-04

- Remove `SchemaEdgeLike` and `CrossEdgeLike` (TODO 1.17): both were zero-member aliases over `EdgeLike<FID,TID>`; unified all same-schema and cross-schema edge signatures onto `EdgeLike` directly, including the Yugabyte stores' polymorphic serialization base

## [0.24.2] - 2026-07-04

- Add `countEdges<E>()` terminal to the traversal DSL: counts raw edges of type `E` from the frontier without fetching edge values or target nodes, avoiding the fan-in undercount of `outgoing<E>(); count()`

## [0.24.1] - 2026-07-04

- Fix `paths()` dropping natural-terminal `INCLUDE_AND_CONTINUE` paths (TODO 1.18): `dfsLoop` now reports whether its subtree emitted and emits an included head's own path when its expansion emitted nothing; `bfsLoop` mirrors this with a per-entry "produced" flag and a `nextDepth < maxDepth` enqueue guard, so a maximal accepted path below `maxDepth` is emitted once without per-prefix duplicates

## [0.24.0] - 2026-07-03

- Replace the typed schema registry with an untyped worker over self-describing NodeIds: `NodeKeyKind` becomes a domain type with a 1:1 canonical `KeyAdapter` map, `RawEdgeLike` is renamed to `EdgeLike`, and `ensureSubgraph` is added for idempotent create-if-missing of a described subgraph

## [0.23.1] - 2026-07-03

- Fix epoch-0 timestamps in Yugabyte stores: stamp ephemeral `created_at`/`updated_at` columns at write time, and set `encodeDefaults = true` on both store serializers so `createdAt`/`updatedAt`/`tags` always persist in the JSON blob instead of being dropped when they equal their default

## [0.23.0] - 2026-07-03

- Make ephemeral (TTL) edges outgoing-only (TODO 1.13): a single atomic YCQL row write replaces the non-atomic reverse+primary dual-write, dropping the `ephemeral_reverse_edges` table and the heal machinery; the cache no longer maintains a reverse index for TTL edges, so ephemeral edges are reachable via `outEdges`/`outgoing` only while persistent edges stay bidirectional

## [0.22.0] - 2026-07-03

- Make `NodeId` keys self-describing (TODO 1.15): a 1-byte header (tag-width ordinal + id-shape kind) prefixes every key so it decodes standalone without a graph-global width or a tag→schema→adapter lookup; `KeyAdapter` collapses to `nodeKeyKind` + raw byte conversion with shared header/Compact defaults, and `MultiSchemaAdapter` drops its adapter registry

## [0.21.0] - 2026-07-02

- Unify the single/multi-schema graph engine (TODO 1.14): `RawEdgeLike`/`SchemaEdgeLike`/`CrossEdgeLike` hierarchy, `SchemaTagWidth.NONE` + `AbyssGraph.singleSchema` zero-overhead entry point, native tag-encoded multi-schema `EdgeKey`, and a universal `NodeId`-frontier traversal engine with first-class cross-schema hops and raw `Path`/`Subgraph`

## [0.20.0] - 2026-07-01

- Add generic ID support via `KeyAdapter`/`NodeId`, adapter-native `EdgeKey`/`ReverseEdgeKey` Hazelcast Compact encoding (eliminating hex-string predicates), and a unified `modifyNode`/`modifyEdge` read-modify-write lambda pattern

## [0.19.0] - 2026-06-30

- Rename `loop` to `paths` across DSL interface, implementation, tests, and README for clarity

## [0.18.0] - 2026-06-30

- Add Neo4j-style `loop` traversal: `TraversalStrategy` (DFS/BFS), `EdgeTraversalDirection` (IN/OUT/BOTH), `Evaluation` (4-state per-node decision), `Path` with `toEitherList()`, and `Flow<Path>` result emitting one path per accepted terminal

## [0.17.0] - 2026-06-30

- Split single `AbyssStoreLike` store into separate `persistentStore` and `ephemeralStore` on `AbyssGraph`; `YugabyteAbyssStoreLike` replaced by `YugabytePersistentStore` (YSQL) and `YugabyteEphemeralStore` (YCQL), each independently nullable

## [0.16.0] - 2026-06-30

- Add `hasTraversal { }` multi-hop frontier filter to the traversal DSL, keeping only frontier nodes where an arbitrary sub-traversal yields a non-empty result

## [0.15.0] - 2026-06-30

- Add `hasOutgoing`/`hasIncoming` frontier connectivity filters to the traversal DSL, enabling in-place AND-conjunction of edge conditions without advancing the frontier

## [0.14.0] - 2026-06-30

- Make `nodes<N>` a non-terminal frontier-mutating step and introduce `collectNodes<N>()` as the explicit terminal, enabling composable multi-hop traversals with intermediate node filters

## [0.13.0] - 2026-06-28

- Switch cache reads to non-blocking `IMap.getAsync()`, freeing IO threads on cache hits; add async self-healing for failed YCQL reverse-edge writes

## [0.12.0] - 2026-06-28

- Document graph algorithms in README with warm-cache correctness notes for `connectedComponents`

## [0.11.0] - 2026-06-28

- Add graph algorithms: `exhaustReachable`/`allReachable` (BFS exhaust to `Subgraph`), `detectCycle`/`hasCycle` (DFS back-edge detection), and `connectedComponents` (weakly connected grouping via `allNodeIds`)

## [0.10.0] - 2026-06-27

- Add `@EdgeConstraint` annotation for opt-in edge endpoint type enforcement; `AbyssError.SchemaError` distinguishes schema violations from referential integrity errors

## [0.9.0] - 2026-06-27

- Add `ephemeral { }` builder for TTL-bound YCQL writes; `transaction { }` is now exclusively persistent (YSQL); TTL removed from per-operation signatures

## [0.8.0] - 2026-06-27

- Add `subgraph()` / `subgraph<N>()` terminal traversal call returning `Subgraph(nodes, edges)` — all visited nodes and traversed edges across all hops

## [0.7.0] - 2026-06-27

- Bump Kotlin to 2.3.21, Hazelcast to 5.6.0, kotlinx-serialization to 1.11.0; replace `kotlinx-datetime` with `kotlin.time.Instant` / `kotlin.time.Clock`

## [0.6.0] - 2026-06-27

- Add `modifyEdge(old, new)` for atomic edge retargeting with integrity check support
- Tune YSQL HikariCP pool: configurable `ysqlMaxPoolSize` (default 20), warm idle, server-side prepared statement caching

## [0.5.0] - 2026-06-27

- Add edge integrity check on creation (`AbyssError.IntegrityError`); disable via `checkIntegrity = false` for bulk loads
- Make YSQL schema and YCQL keyspace configurable to support multiple graphs in one application
- Switch `java.util.UUID` / `java.time.Instant` to `kotlin.uuid.Uuid` / `kotlinx.datetime.Instant` throughout public API
