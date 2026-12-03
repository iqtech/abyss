package pl.iqtech.abyss.graph

/**
 * Write-path observability callback (TODO 2.35, `ai-scripts/MetricsCallbackPlan.md`; write path delivered by
 * issue commit-cache-divergence-and-pool-sizing #4). No metrics-library dependency: the host wires its own
 * backend. Fires once per commit, never per cache hit.
 *
 * Contract: cheap and non-blocking. A throwing listener is caught and logged; it never fails a commit or skips
 * cache population. Times are `System.nanoTime` deltas, the unit is in the parameter name. Calls made after a
 * store commit run inside the commit's non-cancellable section, so a cancelled caller still reports them.
 *
 * The read-side events of TODO 2.35 (store self-heal loads, adjacency preloads, out-scan verdicts) are not here
 * yet; they arrive as further default methods, which is source-compatible.
 */
interface AbyssMetrics {
    /** One store commit. [storeNanos] covers the store call only; [failed] = the store returned Left. */
    fun commit(kind: CommitKind, ops: Int, failed: Boolean, storeNanos: Long) {}

    /**
     * Cache population after a commit. [failedOps] = ops with a failed cache write. In async mode
     * (`asyncCachePopulation`) this fires once, when every write has settled.
     */
    fun cachePopulation(ops: Int, failedOps: Int, nanos: Long) {}

    /**
     * Repair of the ops [cachePopulation] reported as failed; fires only when there were any. [unrepairable] =
     * ops with no store to reload from (cache-only mode: the commit returns Left). [failed] = the repair writes
     * themselves failed, so those keys stay stale.
     */
    fun cacheRepair(ops: Int, unrepairable: Int, failed: Boolean, nanos: Long) {}

    /** The delete fanout to the other store failed ("stale data possible"); the commit itself succeeded. */
    fun deleteFanoutFailed(kind: CommitKind) {}

    /** A chunked batch commit failed after [committed] of [total] ops had committed. */
    fun batchPartiallyCommitted(committed: Int, total: Int) {}

    companion object { val NONE: AbyssMetrics = object : AbyssMetrics {} }
}

enum class CommitKind { TRANSACTION, BATCH, EPHEMERAL }
