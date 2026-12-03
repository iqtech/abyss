# Impl plan, phase #1: a cancelled caller must not leave the cache behind the store

Issue: `issue.md` (this folder), finding #1. Date: 2026-12-03, on 0.37.3 (`fb997e3`).
Phases #2-#4 get their own plans.

## Decisions in force

- **Fix location: the worker, not the stores.** [read] Every commit in main code goes through three worker
  methods: `AbyssSchemaWorker.transaction` (:468), `batchTransaction` (:500) and `ephemeral` (:530).
  `AbyssGraphSchema` (:230, :246) and `Homogeneous/HeterogeneousSchemaGraph.kt:129` all call into them.
  The worker owns cache coherence, so the guard goes there once. A store-level `NonCancellable` would still
  leave a cancellation point between the store's return and `populateCache`.
- **Mechanism:** `withContext(NonCancellable)` from the store call through `populateCache`, including the
  delete fanout, the error-branch logging and the partial-commit `populateCache` in `batchTransaction`.
  Inside it, the store's own `withContext(Dispatchers.IO)` has `NonCancellable` as its parent job, so the
  caller's cancellation can't reach it. The caller sees its cancellation at its next suspension point
  after the worker returns.
- **Refinement of issue.md, open to veto:** call `currentCoroutineContext().ensureActive()` right before
  entering the `NonCancellable` block. A caller already cancelled before the commit starts then doesn't
  commit (`CancellationException`, nothing written). Once inside the block, the commit and the cache
  update finish together. issue.md said "cancelled just before the commit still commits"; this narrows
  that to the window after the check. It's one line, guarded by probe P4.
- **Known ceiling:** in sync mode, `populateCache` now awaits Hazelcast without being cancellable. A hung
  Hazelcast holds the caller until Hazelcast's own invocation timeout (default 120 s, per Hazelcast docs,
  not verified here). Fire-and-forget mode (`asyncCachePopulation`) doesn't wait at all. Accepted: the
  alternative is the divergence this fixes. Mark it with a `ponytail:` comment naming the ceiling.
- **Probes assert what the user sees, not only the map.** [read] A node missing from `nodesMap` heals
  itself, because a cache miss falls back to the store, so the current `nodesMap` assertion understates
  the bug. The damage that lasts is a stale hit (an update or delete leaves the old value cached) and a
  missing adjacency entry on a side that's already populated. Each probe asserts through `g.node(...)` /
  `g.outEdges(...)`.
- **Out of scope:** #2 (cache-failure repair), #3 (dispatcher), #4 (metrics). Fanout writes to the
  *other* store (ephemeral delete fanout in `transaction`, persistent delete fanout in `ephemeral`) are
  inside the block and run to completion, but their failure handling doesn't change.

## Files

| File | Change |
|---|---|
| `abyss-graph/src/test/.../CancelDuringCommitTest.kt` | Blocking fakes for both store kinds; probes P1-P4 |
| `abyss-graph/src/main/.../AbyssSchemaWorker.kt` | `ensureActive()` + `withContext(NonCancellable)` in `transaction`, `batchTransaction`, `ephemeral`; one comment on the first one, which the other two point to |

## Steps

1. **Red: the probes.** Rework `CancelDuringCommitTest`:
   - `BlockingCommitStore` (exists) gains edges (`saveEdge` / `deleteEdge` / `deleteNode`, `loadEdges`)
     and an `armed` flag, so a setup transaction commits without blocking. Only the transaction under
     test waits on the latch. The default `batchTransaction` delegates to `transaction`, so the same fake
     covers the batch path.
   - New `BlockingCommitEphemeralStore`, with the same `Either.catch { withContext(IO) { latch; apply } }`
     shape as `YugabyteEphemeralStore` and `HazelcastEphemeralStore`.
   - Shared helper `cancelMidCommit(store) { tx }`: launch the transaction on `Dispatchers.Default`, wait
     for `commitStarted`, `job.cancel()`, release the latch, `join()`, assert `job.isCancelled`.
   - Data: five nodes a-e (odd count). Setup edges a>b and a>d, so a has out-degree 2 and the others
     less, and a's out side is populated before the transaction under test.
   - **P1, `transaction`, three cases:**
     - (a) cancelled `modifyNode(b)` renaming b to b2: `g.node(b)` must return b2, not the stale b.
     - (b) cancelled `addEdge(a>c)` after `g.outEdges(a)` warmed the side: `g.outEdges(a)` must be
       {a-b, a-c, a-d}.
     - (c) cancelled `removeNode(e)`: `g.node(e)` must be absent.
     - Each case also asserts that the store holds the write, so a red can't come from the fake.
   - **P2, `batchTransaction`:** case (b) through `g.batchTransaction(batchSize = 2)`.
   - **P3, `ephemeral`:** cancelled ephemeral `addNode(x, ttl = 60 s)`: the ephemeral store holds x, and
     `nodesMap[x]` holds x. The read path for ephemeral nodes goes to the ephemeral store on a miss, so
     the map is the honest assertion here; this exception is documented in the test.
   - **P4, cancel before commit:** inside the tx block, `addNode(x)` followed by
     `currentCoroutineContext().job.cancel()`. An `addNode` with no edges does no reads in `preCommit`,
     so nothing suspends before the worker. Expect the store and `nodesMap` without x, and the job
     cancelled.
   - Run. Expected red: P1a, P1b, P1c, P2 and P3, each on its cache/read assertion. P1c on the stale
     node. P4 goes red too: without the fix nothing checks for cancellation before the commit, so x is
     committed. Record the actual messages in changelog.md.
2. **Fix** in `AbyssSchemaWorker`, the same shape in all three methods:
   ```
   currentCoroutineContext().ensureActive()
   return withContext(NonCancellable) {
       // existing body from the store call through populateCache and the debug log;
       // early returns become return@withContext storeResult
   }
   ```
   Comment on `transaction`: the commit lands even if the caller is cancelled (blocking JDBC can't be
   interrupted, and `withContext` drops the result on a cancelled caller), so the commit and the cache
   update are one unit. Point to this issue, plus the `ponytail:` ceiling note from above.
   Run the probes: all green.
3. **Mutation checks**, each run separately and then reverted:
   - A: drop `NonCancellable` from `transaction`. Expect red on P1a-c.
   - B: drop it from `batchTransaction`. Expect red on P2.
   - C: drop it from `ephemeral`. Expect red on P3.
   - D: drop `ensureActive()` from `transaction`. Expect red on P4.
4. **Full suite:** `./gradlew build` (YB container up, for the store module). Report the counts.
5. **Record:** a changelog.md line for phase #1 with the red messages and the mutation results. Then make
   a rollback-point commit on `dev` if you set that protocol for this item; otherwise wait for "commit".
