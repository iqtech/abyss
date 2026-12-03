package pl.iqtech.abyss.store.yugabyte

/**
 * Per-JDBC-call timing for [YugabytePersistentStore] (issue commit-cache-divergence-and-pool-sizing #4).
 *
 * Exists because every JDBC call runs on the store's own dispatcher with one thread per pooled connection
 * (phase #3): Hikari's acquire time stays near zero, and the wait for a connection happens in the dispatcher's
 * queue instead, which nothing outside the store can tell apart from the run time. [queuedNanos] is that queue
 * wait; [runNanos] is the JDBC work, including connection acquire and transient-abort retries with their backoff.
 *
 * Contract: cheap and non-blocking; a throwing listener is caught and logged, never fails the call. Times are
 * `System.nanoTime` deltas.
 */
interface YsqlStoreMetrics {
    fun call(op: YsqlOp, queuedNanos: Long, runNanos: Long, failed: Boolean) {}

    companion object { val NONE: YsqlStoreMetrics = object : YsqlStoreMetrics {} }
}

enum class YsqlOp { LOAD_NODE, LOAD_NODES, LOAD_EDGE, LOAD_EDGES, LOAD_IN_EDGES, COMMIT, COMMIT_BATCH }
