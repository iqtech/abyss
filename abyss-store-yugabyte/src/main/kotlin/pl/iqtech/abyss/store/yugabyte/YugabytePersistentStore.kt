package pl.iqtech.abyss.store.yugabyte

import arrow.core.Either
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.SerializersModuleCollector
import kotlinx.serialization.modules.plus
import org.slf4j.LoggerFactory
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreLike
import pl.iqtech.abyss.store.api.AbyssStoreTransactionLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.StoredEdge
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.NodeVersion
import pl.iqtech.abyss.store.api.WithHistory
import pl.iqtech.abyss.store.api.abyssSerializersModule
import java.io.Closeable
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.util.Arrays
import javax.sql.DataSource
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import java.time.OffsetDateTime

private sealed interface PersistentOp {
    data class SaveNode(val id: NodeId, val node: NodeLike<*>, val tags: Set<String>) : PersistentOp
    data class SaveEdge(val fromId: NodeId, val toId: NodeId, val edge: EdgeLike<*, *>, val tags: Set<String>) : PersistentOp
    data class DeleteNode(val id: NodeId) : PersistentOp
    data class DeleteEdge(val fromId: NodeId, val toId: NodeId, val type: String) : PersistentOp
}

private val NO_BYTES = ByteArray(0)

// Row identity for lock ordering: (table, primary key). Op kind is deliberately NOT part of it —
// ordering by op class (all saves, then all deletes) still deadlocks, because two transactions can
// reach the same row through different classes: A = {Save x, Delete y}, B = {Save y, Delete x}.
// Only ordering on the row itself removes the cycle.
private fun PersistentOp.lockKey(): Triple<Int, ByteArray, ByteArray> = when (this) {
    is PersistentOp.SaveNode   -> Triple(0, id.bytes, NO_BYTES)
    is PersistentOp.DeleteNode -> Triple(0, id.bytes, NO_BYTES)
    is PersistentOp.SaveEdge   -> Triple(1, fromId.bytes, toId.bytes)
    is PersistentOp.DeleteEdge -> Triple(1, fromId.bytes, toId.bytes)
}

private val LOCK_ORDER = Comparator<PersistentOp> { a, b ->
    val (ta, fa, sa) = a.lockKey()
    val (tb, fb, sb) = b.lockKey()
    when {
        ta != tb -> ta.compareTo(tb)
        else -> Arrays.compareUnsigned(fa, fb).let { if (it != 0) it else Arrays.compareUnsigned(sa, sb) }
    }
}

class YugabytePersistentStore(
    private val ysql: DataSource,
    module: SerializersModule = EmptySerializersModule(),
    private val ysqlSchema: String = "abyss",
    private val metrics: YsqlStoreMetrics = YsqlStoreMetrics.NONE,
) : AbyssStoreLike, Closeable {

    private val log = LoggerFactory.getLogger(YugabytePersistentStore::class.java)

    // Issue commit-cache-divergence-and-pool-sizing #3: every JDBC call runs on this dispatcher, never on the
    // shared Dispatchers.IO. One thread per pooled connection: a caller waiting for a connection waits suspended
    // in this queue (no thread held, still cancellable) instead of blocking an IO thread inside Hikari's
    // getConnection, and other blocking work on Dispatchers.IO (Hazelcast) no longer competes with JDBC for IO's
    // 64 threads. A limitedParallelism view of Dispatchers.IO is not capped by IO's own limit (kotlinx-coroutines
    // Dispatchers.IO "elasticity"), so a pool above 64 is actually used.
    // unwrap, not a cast: a wrapping DataSource (a metrics proxy) still resolves to the Hikari pool.
    // ponytail: a foreign DataSource gets 64, today's effective cap; add a constructor parameter when one needs more.
    internal val poolSize: Int = runCatching { ysql.unwrap(HikariDataSource::class.java).maximumPoolSize }.getOrDefault(64)
    private val io = Dispatchers.IO.limitedParallelism(poolSize)

    // Issue #4 (D2): a JDBC call on `io`, timed as queue wait (call -> block start) and run (the block, including
    // connection acquire and transient-abort retries). A caller cancelled while still queued reports its wait,
    // run 0, failed. Listener calls are caught: metrics never fail a JDBC call.
    // ponytail: only the 7 point/commit sites are timed; scans and streams (launch/flowOn) live as long as their
    // consumer, so a run time means nothing there.
    private suspend fun <T> onIo(op: YsqlOp, block: suspend () -> T): T {
        val queuedAt = System.nanoTime()
        var startedAt = 0L
        var failed = true
        try {
            return withContext(io) { startedAt = System.nanoTime(); block().also { failed = false } }
        } finally {
            val end = System.nanoTime()
            val started = if (startedAt == 0L) end else startedAt
            try { metrics.call(op, started - queuedAt, end - started, failed) }
            catch (e: Exception) { log.warn("YsqlStoreMetrics listener threw; ignored [op={}]", op, e) }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        classDiscriminator = "type"
        serializersModule = abyssSerializersModule + module
    }

    @Suppress("UNCHECKED_CAST")
    private val nodeSer = PolymorphicSerializer(NodeLike::class) as kotlinx.serialization.KSerializer<NodeLike<*>>
    @Suppress("UNCHECKED_CAST")
    private val edgeSer = PolymorphicSerializer(EdgeLike::class) as kotlinx.serialization.KSerializer<EdgeLike<*, *>>

    // Resolved eagerly from the module, as TypeTagRegistry does: a cache filled on first save is empty
    // after a restart, and a delete of a history type would then skip the cascade. The class picks a
    // save's statement, so batches group without serializing. Deletes bind the plain serial names, since
    // only the deleted row knows its type, and a type outside this module (rolling deploy) must cascade.
    private val nodeTypes = NodeTypeCollector().also { json.serializersModule.dumpTo(it) }.found
    private val historyClasses = nodeTypes.keys.filterTo(HashSet()) { it.isAnnotationPresent(WithHistory::class.java) }
    private val plainTypes = (nodeTypes - historyClasses).values.toTypedArray()

    private val nodeConflictUpdate = "ON CONFLICT (id) DO UPDATE SET type = EXCLUDED.type, data = EXCLUDED.data, " +
        "tags = ARRAY(SELECT DISTINCT UNNEST(n.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at, version = n.version + 1"
    private val historyFromUpsert = "RETURNING id, version, type, data, updated_at) " +
        "INSERT INTO $ysqlSchema.node_history (node_id, version, type, data, updated_at) SELECT id, version, type, data, updated_at FROM u"
    private val upsertNodeWithHistory =
        "WITH u AS (INSERT INTO $ysqlSchema.nodes AS n (id, type, data, tags, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) " +
        "$nodeConflictUpdate $historyFromUpsert"
    // One statement per group, fed by parallel arrays: a data-modifying CTE isn't rewritten into a multi-row
    // INSERT, so executeBatch would cost a round trip per op. Tags travel as one literal per row, because
    // PostgreSQL arrays are rectangular and can't hold an array per row.
    private val upsertNodesWithHistory =
        "WITH input AS (SELECT * FROM unnest(?::bytea[], ?::text[], ?::text[], ?::text[], ?::timestamptz[], ?::timestamptz[]) " +
        "AS r(id, type, data, tags, created_at, updated_at)), " +
        "u AS (INSERT INTO $ysqlSchema.nodes AS n (id, type, data, tags, created_at, updated_at) " +
        "SELECT id, type, data::jsonb, tags::text[], created_at, updated_at FROM input " +
        "$nodeConflictUpdate $historyFromUpsert"
    // Returns no rows, so it batches. Scalar subquery, not `USING d`: a plain type yields NULL and the
    // history scan issues no storage request, while YB plans the join as a Batched Nested Loop that binds
    // a 1024-slot array per statement (nodes-history idea.md, P1: +5% against +18-24% on a bare delete).
    private val deleteNodeWithHistory =
        "WITH d AS (DELETE FROM $ysqlSchema.nodes WHERE id = ? RETURNING id, type) " +
        "DELETE FROM $ysqlSchema.node_history WHERE node_id = (SELECT id FROM d WHERE NOT (type = ANY(?)))"

    override suspend fun loadNode(id: NodeId): Either<AbyssError, Pair<NodeLike<*>?, kotlin.time.Duration?>> =
        Either.catch {
            onIo(YsqlOp.LOAD_NODE) { queryNodeYsql(id)?.let { it to null } ?: (null to null) }
        }.mapLeft { AbyssError.Unexpected(it) }

    // Multi-key point read (TODO 2.30). Verified against the live container (YB 2025.1.0.1,
    // EXPLAIN ANALYZE DIST): `id = ANY(?)` on the hash PK plans as `Index Scan using nodes_pkey` with
    // `Index Cond: (id = ANY (...))` and costs **1** storage read request for 128 ids, against 128
    // for the same ids read one at a time. Callers chunk the id set (AbyssSchemaWorker) so the bound
    // parameter array stays bounded. `remaining` is null for every row — persistent rows have no TTL,
    // same contract as loadNode above.
    override suspend fun loadNodes(ids: Collection<NodeId>): Either<AbyssError, Map<NodeId, Pair<NodeLike<*>?, kotlin.time.Duration?>>> =
        Either.catch {
            if (ids.isEmpty()) emptyMap() else onIo(YsqlOp.LOAD_NODES) { queryNodesYsql(ids) }
        }.mapLeft { AbyssError.Unexpected(it) }

    override suspend fun loadEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Pair<EdgeLike<*, *>?, kotlin.time.Duration?>> =
        Either.catch {
            onIo(YsqlOp.LOAD_EDGE) { queryEdgeYsql(fromId, toId, type)?.let { it to null } ?: (null to null) }
        }.mapLeft { AbyssError.Unexpected(it) }

    override suspend fun loadEdges(fromId: NodeId): Either<AbyssError, List<StoredEdge>> =
        Either.catch {
            onIo(YsqlOp.LOAD_EDGES) { queryEdgesYsql("from_id", fromId, "to_id").map { (to, edge, toType) -> StoredEdge(fromId, to, edge, null, toType) } }
        }.mapLeft { AbyssError.Unexpected(it) }

    override suspend fun loadInEdges(toId: NodeId): Either<AbyssError, List<StoredEdge>> =
        Either.catch {
            onIo(YsqlOp.LOAD_IN_EDGES) { queryEdgesYsql("to_id", toId, "from_id").map { (from, edge, fromType) -> StoredEdge(from, toId, edge, null, fromType) } }
        }.mapLeft { AbyssError.Unexpected(it) }

    override suspend fun transaction(block: suspend AbyssStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
        Either.catch {
            val tx = PersistentTransaction()
            tx.block()
            if (tx.ops.isNotEmpty()) onIo(YsqlOp.COMMIT) { commitYsql(tx.ops) }
        }.mapLeft { AbyssError.Unexpected(it) }

    // Bulk-load path, independent of transaction()/commitYsql: commits ops in chunks of `batchSize`,
    // each chunk its own DB transaction via JDBC addBatch()/executeBatch() instead of one
    // executeUpdate() per op. Trades whole-call atomicity for throughput and bounded per-transaction
    // size — a failing chunk rolls back, but chunks already committed before it stay committed.
    override suspend fun batchTransaction(
        batchSize: Int,
        block: suspend AbyssStoreTransactionLike.() -> Unit
    ): Either<AbyssError, Unit> =
        Either.catch {
            val tx = PersistentTransaction()
            tx.block()
            if (tx.ops.isNotEmpty()) onIo(YsqlOp.COMMIT_BATCH) { commitYsqlBatched(tx.ops, batchSize) }
        }.mapLeft { e ->
            if (e is PartialBatchFailure) AbyssError.BatchPartiallyCommitted(e.committedOps, e.original)
            else AbyssError.Unexpected(e)
        }

    override fun close() {
        runCatching { (ysql as? Closeable)?.close() }.onFailure { log.warn("Failed to close YSQL DataSource", it) }
    }

    // Admin/orphan-sweep scan (TODO 1.23). Two genuinely different paths, proven in
    // YsqlPartitionScanFeasibilityTest: tag == null fans out over yb_hash_code(id) ranges (0..65535);
    // tag != null is one plain GIN `tags @>` query with NO hash-range fan-out — combining the two
    // doesn't parallelize (the GIN scan fetches every tag match globally regardless, proven via
    // EXPLAIN ANALYZE), so pretending otherwise would just re-scan the same match N times.
    override fun scanNodeIds(tag: String?, parallelism: Int): Flow<NodeId> = channelFlow {
        if (tag != null) {
            launch(io) {
                snapshotRead { conn ->
                    conn.prepareStatement("SELECT id FROM $ysqlSchema.nodes WHERE tags @> ?").apply { fetchSize = 500 }.use { stmt ->
                        stmt.setArray(1, conn.createArrayOf("text", arrayOf(tag)))
                        val rs = stmt.executeQuery()
                        while (rs.next()) send(NodeId(rs.getBytes("id")))
                    }
                }
            }
            return@channelFlow
        }
        hashCodeRanges(parallelism).forEach { (lo, hi) ->
            launch(io) {
                snapshotRead { conn ->
                    conn.prepareStatement(
                        "SELECT id FROM $ysqlSchema.nodes WHERE yb_hash_code(id) BETWEEN ? AND ?"
                    ).apply { fetchSize = 500 }.use { stmt ->
                        stmt.setInt(1, lo)
                        stmt.setInt(2, hi)
                        val rs = stmt.executeQuery()
                        while (rs.next()) send(NodeId(rs.getBytes("id")))
                    }
                }
            }
        }
    }

    override fun scanEdgeIds(parallelism: Int): Flow<Pair<NodeId, NodeId>> = channelFlow {
        hashCodeRanges(parallelism).forEach { (lo, hi) ->
            launch(io) {
                snapshotRead { conn ->
                    conn.prepareStatement(
                        "SELECT from_id, to_id FROM $ysqlSchema.edges WHERE yb_hash_code(from_id) BETWEEN ? AND ?"
                    ).apply { fetchSize = 500 }.use { stmt ->
                        stmt.setInt(1, lo)
                        stmt.setInt(2, hi)
                        val rs = stmt.executeQuery()
                        while (rs.next()) send(NodeId(rs.getBytes("from_id")) to NodeId(rs.getBytes("to_id")))
                    }
                }
            }
        }
    }

    // Whole-value type scan (TODO 1.33): one streamed query on idx_nodes_type, O(matches). autoCommit
    // off is what turns fetchSize into a server-side cursor; with it on the driver materializes the
    // whole result (TypeScanFeasibilityTest: 58.9 MB vs 0.2 MB held for 129,800 rows). So the scan is
    // ONE transaction on one snapshot, bounded by timestamp_history_retention_interval_sec, and it holds
    // one pooled connection for as long as the flow is collected. Read-only, so it ends in a rollback,
    // on completion, failure and cancellation alike.
    // ponytail: index path only. Above ~2% type share a pkey-hinted yb_hash_code fan-out is faster
    // (ai-scripts/TypeIndexScanPlan.md §5.2); route to it when a large-type scan shows up.
    override fun scanNodesOfType(type: String): Either<AbyssError, Flow<Pair<NodeId, NodeLike<*>>>> = Either.Right(flow {
        snapshotRead { conn ->
            conn.prepareStatement("SELECT id, data FROM $ysqlSchema.nodes WHERE type = ?").apply { fetchSize = 500 }.use { stmt ->
                stmt.setString(1, type)
                val rs = stmt.executeQuery()
                while (rs.next()) emit(NodeId(rs.getBytes("id")) to json.decodeFromString(nodeSer, rs.getString("data")))
            }
        }
    }.flowOn(io))

    // nodes-history phase E. One tablet (node_id HASH), a range on the version ASC key: no sort, no
    // index (EXPLAIN verified on the dev YB). Streamed like scanNodesOfType: pgjdbc only uses a cursor with
    // autocommit off. An early stop (take/first) cancels the flow, which closes the cursor and returns the
    // connection (NodeHistoryReadTest #19).
    override fun loadNodeHistory(id: NodeId, from: Long, limit: Int): Either<AbyssError, Flow<NodeVersion<NodeLike<*>>>> {
        if (from < 1) return Either.Left(AbyssError.InvalidArgument("history from must be >= 1, was $from"))
        if (limit <= 0) return Either.Left(AbyssError.InvalidArgument("history limit must be > 0, was $limit"))
        return Either.Right(flow {
            ysql.connection.use { conn ->
                conn.autoCommit = false
                try {
                    conn.prepareStatement(
                        "SELECT version, data, updated_at FROM $ysqlSchema.node_history WHERE node_id = ? AND version >= ? ORDER BY version ASC LIMIT ?"
                    ).apply { fetchSize = 500 }.use { stmt ->
                        stmt.setBytes(1, id.bytes)
                        stmt.setLong(2, from)
                        stmt.setInt(3, limit)
                        val rs = stmt.executeQuery()
                        while (rs.next()) emit(NodeVersion(
                            rs.getLong("version"),
                            json.decodeFromString(nodeSer, rs.getString("data")),
                            // OffsetDateTime, not getTimestamp: no JVM-zone hop (the fall-back hour, NodeHistoryTest #10).
                            rs.getObject("updated_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
                        ))
                    }
                } finally {
                    runCatching { conn.rollback() }
                }
            }
        }.flowOn(io))
    }

    // A multi-row read across tablets, under concurrent writes, needs a read restart once a later tablet
    // sees a write inside the clock-skew window. YSQL can't restart once rows have reached the client:
    // a streamed cursor silently REPLAYS the rows already sent from a newer snapshot (duplicates, mixed
    // snapshots), and an autocommit query past ysql_output_buffer_size fails with "Restart read required"
    // (ScanReadRestartTest 1-4). READ ONLY DEFERRABLE waits out max_clock_skew_usec once (~500 ms default),
    // then reads a snapshot that can't need a restart. It takes no locks, while a read-write SERIALIZABLE
    // read takes STRONG_READ per tablet and blocks writers (verified on YB 2025.1, flow
    // scannodesoftype-read-restart/probes). autoCommit off also makes fetchSize a server-side cursor.
    // Read-only, so it ends in a rollback.
    private inline fun <T> snapshotRead(block: (Connection) -> T): T = ysql.connection.use { conn ->
        conn.autoCommit = false
        try {
            conn.createStatement().use { it.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE, READ ONLY, DEFERRABLE") }
            block(conn)
        } finally {
            runCatching { conn.rollback() }
        }
    }

    // yb_hash_code() is bounded 0..65535 (proven in YsqlPartitionScanFeasibilityTest); splits it into
    // `parallelism` disjoint inclusive ranges for a channelFlow fan-out.
    private fun hashCodeRanges(parallelism: Int): List<Pair<Int, Int>> {
        val chunkSize = (65536 + parallelism - 1) / parallelism
        return (0 until parallelism).map { i -> (i * chunkSize) to minOf((i + 1) * chunkSize - 1, 65535) }
    }

    private fun queryNodeYsql(id: NodeId): NodeLike<*>? =
        ysql.connection.use { conn ->
            conn.prepareStatement("SELECT data FROM $ysqlSchema.nodes WHERE id = ?").use { stmt ->
                stmt.setBytes(1, id.bytes)
                val rs = stmt.executeQuery()
                if (!rs.next()) return null
                json.decodeFromString(nodeSer, rs.getString("data"))
            }
        }

    private fun queryNodesYsql(ids: Collection<NodeId>): Map<NodeId, Pair<NodeLike<*>?, kotlin.time.Duration?>> =
        ysql.connection.use { conn ->
            conn.prepareStatement("SELECT id, data FROM $ysqlSchema.nodes WHERE id = ANY(?)").use { stmt ->
                stmt.setArray(1, conn.createArrayOf("bytea", ids.map { it.bytes }.toTypedArray()))
                val rs = stmt.executeQuery()
                buildMap { while (rs.next()) put(NodeId(rs.getBytes("id")), json.decodeFromString(nodeSer, rs.getString("data")) to null) }
            }
        }

    private fun queryEdgeYsql(fromId: NodeId, toId: NodeId, type: String): EdgeLike<*, *>? =
        ysql.connection.use { conn ->
            conn.prepareStatement(
                "SELECT data FROM $ysqlSchema.edges WHERE from_id = ? AND to_id = ? AND type = ?"
            ).use { stmt ->
                stmt.setBytes(1, fromId.bytes)
                stmt.setBytes(2, toId.bytes)
                stmt.setString(3, type)
                val rs = stmt.executeQuery()
                if (!rs.next()) return null
                json.decodeFromString(edgeSer, rs.getString("data"))
            }
        }

    // whereCol/selectCol are internal constants ("from_id"/"to_id"), never user input. The LEFT JOIN
    // returns the scanned-toward neighbor's node type in the same round trip (null for a dangling edge
    // whose endpoint node doesn't exist) so a cold adjacency warm resolves neighbor @TypeTags without a
    // point-read per neighbor. Join is on the neighbor's PK (indexed), so it adds probes, not round trips.
    private fun queryEdgesYsql(whereCol: String, id: NodeId, selectCol: String): List<Triple<NodeId, EdgeLike<*, *>, String?>> =
        ysql.connection.use { conn ->
            conn.prepareStatement(
                "SELECT e.$selectCol, e.data, n.type AS neighbor_type FROM $ysqlSchema.edges e " +
                "LEFT JOIN $ysqlSchema.nodes n ON n.id = e.$selectCol WHERE e.$whereCol = ?"
            ).use { stmt ->
                stmt.setBytes(1, id.bytes)
                val rs = stmt.executeQuery()
                buildList { while (rs.next()) add(Triple(NodeId(rs.getBytes(selectCol)), json.decodeFromString(edgeSer, rs.getString("data")), rs.getString("neighbor_type"))) }
            }
        }

    private fun <T> jsonPair(ser: SerializationStrategy<T>, value: T): Pair<String, String> {
        val el = json.encodeToJsonElement(ser, value)
        return el.jsonObject["type"]!!.jsonPrimitive.content to el.toString()
    }

    // IoT.md finding 1: two concurrent transactions that stage the same rows in different orders
    // deadlock, and YB's error is non-retryable at the query layer ("query layer retry isn't
    // possible because this is not the first command in the transaction"), so it surfaces to the
    // caller as an outright failure. Taking every row lock in one globally consistent order breaks
    // the cycle. sortedWith is STABLE, so several ops on the SAME row keep the caller's relative
    // order — a SaveNode(x) followed by DeleteNode(x) still resolves the way it was written. Safe to
    // reorder across distinct rows because this commit issues no reads, and the schema carries no
    // foreign keys or triggers (see ysql-schema.sql); if an FK is ever added for the dangling-edge
    // backstop it must be DEFERRABLE INITIALLY DEFERRED, or it will re-impose node-before-edge order.
    // Single-op transactions have nothing to reorder, so they skip the sort entirely — that is the whole
    // per-event ingest path. They can still be aborted under contention (40001 on the plain upsert; the
    // history CTE hit 40P01 in single-statement transactions), and retryTransientAbort covers that, not
    // the sort.
    // ponytail: the key stops at (from_id, to_id); the third PK column, `type`, is only reachable by
    // serializing the edge (jsonPair), which happens below. Residual window: two concurrent txns
    // writing the SAME node pair with DIFFERENT edge types in opposite order. If that ever shows up,
    // hoist jsonPair above the sort and extend the key.
    // Deliberately NOT applied to commitYsqlBatched, and that is a design decision, not a gap: the
    // batched path exists for homogeneous work — bulk import, or one batch of ops per event — so it
    // does not produce the mixed cross-key staging order this sort defends against. Sorting it would
    // also cost more than it buys: a global sort moves ops across chunk boundaries, breaking
    // AbyssSchemaWorker's `ops.take(committed)` cache replay and splitting a RemoveNode from its
    // cascaded edges. If a caller ever does drive contended mixed-order writes through it, the fix is
    // a per-chunk sort (the chunk is the transaction there, so per-chunk ordering is sufficient).
    private suspend fun commitYsql(unordered: List<PersistentOp>) {
        val ops = if (unordered.size < 2) unordered else unordered.sortedWith(LOCK_ORDER)
        ysql.connection.use { conn ->
            conn.autoCommit = false
            retryTransientAbort { try {
                val upsertNode = conn.prepareStatement(
                    "INSERT INTO $ysqlSchema.nodes AS n (id, type, data, tags, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (id) DO UPDATE SET type = EXCLUDED.type, data = EXCLUDED.data, " +
                    "tags = ARRAY(SELECT DISTINCT UNNEST(n.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at, " +
                    "version = n.version + 1"
                )
                val upsertEdge = conn.prepareStatement(
                    "INSERT INTO $ysqlSchema.edges AS e (from_id, to_id, type, data, tags, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                    "ON CONFLICT (from_id, to_id, type) DO UPDATE SET data = EXCLUDED.data, " +
                    "tags = ARRAY(SELECT DISTINCT UNNEST(e.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at"
                )
                val upsertHistory = conn.prepareStatement(upsertNodeWithHistory)
                val delNode = conn.prepareStatement(deleteNodeWithHistory)
                val delEdge = conn.prepareStatement("DELETE FROM $ysqlSchema.edges WHERE from_id = ? AND to_id = ? AND type = ?")
                val plain = conn.createArrayOf("text", plainTypes)
                for (op in ops) when (op) {
                    is PersistentOp.SaveNode -> {
                        val (type, data) = jsonPair(nodeSer, op.node)
                        val upsert = if (op.node.javaClass in historyClasses) upsertHistory else upsertNode
                        upsert.setBytes(1, op.id.bytes)
                        upsert.setString(2, type)
                        upsert.setObject(3, data, Types.OTHER)
                        upsert.setArray(4, conn.createArrayOf("text", op.tags.toTypedArray()))
                        upsert.setTimestamp(5, Timestamp.from(op.node.createdAt.toJavaInstant()))
                        upsert.setTimestamp(6, Timestamp.from(op.node.updatedAt.toJavaInstant()))
                        upsert.executeUpdate()
                    }
                    is PersistentOp.SaveEdge -> {
                        val (type, data) = jsonPair(edgeSer, op.edge)
                        upsertEdge.setBytes(1, op.fromId.bytes)
                        upsertEdge.setBytes(2, op.toId.bytes)
                        upsertEdge.setString(3, type)
                        upsertEdge.setObject(4, data, Types.OTHER)
                        upsertEdge.setArray(5, conn.createArrayOf("text", op.tags.toTypedArray()))
                        upsertEdge.setTimestamp(6, Timestamp.from(op.edge.createdAt.toJavaInstant()))
                        upsertEdge.setTimestamp(7, Timestamp.from(op.edge.updatedAt.toJavaInstant()))
                        upsertEdge.executeUpdate()
                    }
                    is PersistentOp.DeleteNode -> { delNode.setBytes(1, op.id.bytes); delNode.setArray(2, plain); delNode.executeUpdate() }
                    is PersistentOp.DeleteEdge -> {
                        delEdge.setBytes(1, op.fromId.bytes)
                        delEdge.setBytes(2, op.toId.bytes)
                        delEdge.setString(3, op.type)
                        delEdge.executeUpdate()
                    }
                }
                conn.commit()
            } catch (e: Throwable) {
                conn.rollback()
                throw e
            } }
        }
    }

    // ysql-commit-retry-on-conflict: YB aborts a contended read-committed transaction with 40001
    // (serialization) or 40P01 (deadlock) when its query layer can't retry the statement itself. The
    // attempt rolled back as a whole, the commit issues no reads, and every op is an upsert or an
    // unconditional delete, so re-running the attempt is exact. Any other error fails on the first attempt.
    // The driver puts the abort's SQLState on the thrown exception itself, BatchUpdateException included
    // (CommitRetryTest driver case), so no cause-chain walk.
    // ponytail: 3 attempts with 10–50 ms jitter are the issue's starting values; measure before tuning.
    // The connection stays held across the backoff.
    private suspend inline fun <T> retryTransientAbort(attempt: () -> T): T {
        var n = 1
        while (true) {
            try {
                return attempt()
            } catch (e: SQLException) {
                if (n >= RETRY_ATTEMPTS || e.sqlState !in TRANSIENT_ABORTS) throw e
                log.debug("Transient abort {} on attempt {}/{}, retrying", e.sqlState, n, RETRY_ATTEMPTS)
                n++
                delay(Random.nextLong(10, 50))
            }
        }
    }

    // Independent of commitYsql (own inline binding, not shared with it) — kept that way
    // deliberately so this never risks the existing, already-tested single-transaction commit path.
    // One connection for the whole call, but one conn.commit() per chunk (bounded transaction size).
    // Within a chunk, consecutive ops of the same statement are run-length-grouped into one
    // addBatch()/executeBatch() round, preserving the caller's original cross-type op order (so a
    // mixed AddNode(X)/RemoveNode(X) sequence within one chunk still resolves the same way
    // commitYsql's op-by-op execution would). History saves run as one multi-row statement instead.
    private suspend fun commitYsqlBatched(ops: List<PersistentOp>, batchSize: Int) {
        ysql.connection.use { conn ->
            conn.autoCommit = false
            val upsertNode = conn.prepareStatement(
                "INSERT INTO $ysqlSchema.nodes AS n (id, type, data, tags, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (id) DO UPDATE SET type = EXCLUDED.type, data = EXCLUDED.data, " +
                "tags = ARRAY(SELECT DISTINCT UNNEST(n.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at, " +
                "version = n.version + 1"
            )
            val upsertEdge = conn.prepareStatement(
                "INSERT INTO $ysqlSchema.edges AS e (from_id, to_id, type, data, tags, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (from_id, to_id, type) DO UPDATE SET data = EXCLUDED.data, " +
                "tags = ARRAY(SELECT DISTINCT UNNEST(e.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at"
            )
            val upsertHistory = conn.prepareStatement(upsertNodesWithHistory)
            val delNode = conn.prepareStatement(deleteNodeWithHistory)
            val delEdge = conn.prepareStatement("DELETE FROM $ysqlSchema.edges WHERE from_id = ? AND to_id = ? AND type = ?")
            val plain = conn.createArrayOf("text", plainTypes)

            fun statementOf(op: PersistentOp) = when (op) {
                is PersistentOp.SaveNode -> if (op.node.javaClass in historyClasses) upsertHistory else upsertNode
                is PersistentOp.SaveEdge -> upsertEdge
                is PersistentOp.DeleteNode -> delNode
                is PersistentOp.DeleteEdge -> delEdge
            }

            fun bind(op: PersistentOp): java.sql.PreparedStatement = when (op) {
                is PersistentOp.SaveNode -> {
                    val (type, data) = jsonPair(nodeSer, op.node)
                    upsertNode.setBytes(1, op.id.bytes)
                    upsertNode.setString(2, type)
                    upsertNode.setObject(3, data, Types.OTHER)
                    upsertNode.setArray(4, conn.createArrayOf("text", op.tags.toTypedArray()))
                    upsertNode.setTimestamp(5, Timestamp.from(op.node.createdAt.toJavaInstant()))
                    upsertNode.setTimestamp(6, Timestamp.from(op.node.updatedAt.toJavaInstant()))
                    upsertNode
                }
                is PersistentOp.SaveEdge -> {
                    val (type, data) = jsonPair(edgeSer, op.edge)
                    upsertEdge.setBytes(1, op.fromId.bytes)
                    upsertEdge.setBytes(2, op.toId.bytes)
                    upsertEdge.setString(3, type)
                    upsertEdge.setObject(4, data, Types.OTHER)
                    upsertEdge.setArray(5, conn.createArrayOf("text", op.tags.toTypedArray()))
                    upsertEdge.setTimestamp(6, Timestamp.from(op.edge.createdAt.toJavaInstant()))
                    upsertEdge.setTimestamp(7, Timestamp.from(op.edge.updatedAt.toJavaInstant()))
                    upsertEdge
                }
                is PersistentOp.DeleteNode -> delNode.apply { setBytes(1, op.id.bytes); setArray(2, plain) }
                is PersistentOp.DeleteEdge -> delEdge.apply {
                    setBytes(1, op.fromId.bytes)
                    setBytes(2, op.toId.bytes)
                    setString(3, op.type)
                }
            }

            // Instants as ISO text: a Timestamp array element is sent as local time with no offset, which
            // is ambiguous in the fall-back hour. Conflict keys keep a group's ids distinct.
            fun saveHistoryGroup(group: List<PersistentOp>) {
                val saves = group.map { it as PersistentOp.SaveNode }
                val rows = saves.map { jsonPair(nodeSer, it.node) }
                upsertHistory.setArray(1, conn.createArrayOf("bytea", saves.map { it.id.bytes }.toTypedArray()))
                upsertHistory.setArray(2, conn.createArrayOf("text", rows.map { it.first }.toTypedArray()))
                upsertHistory.setArray(3, conn.createArrayOf("text", rows.map { it.second }.toTypedArray()))
                upsertHistory.setArray(4, conn.createArrayOf("text", saves.map { conn.createArrayOf("text", it.tags.toTypedArray()).toString() }.toTypedArray()))
                upsertHistory.setArray(5, conn.createArrayOf("timestamptz", saves.map { it.node.createdAt.toString() }.toTypedArray()))
                upsertHistory.setArray(6, conn.createArrayOf("timestamptz", saves.map { it.node.updatedAt.toString() }.toTypedArray()))
                upsertHistory.executeUpdate()
            }

            // Stably groups each run of saves, node and edge alike, by statement, first seen first, so a mixed
            // chunk costs one round per statement rather than one per change of statement (history vs plain
            // nodes over 10007 ops: 8.2x, nodes-history idea.md; alternating node and edge saves: 498 vs 7712
            // ops/s, flow batch-partition-node-and-edge-saves). Per-row order holds: a row always binds the
            // same statement (node type is immutable, an edge's type is in its key), node and edge rows never
            // coincide, the tables have no FKs or triggers, and deletes stay in place as run boundaries.
            // Ops stay inside their chunk, so the worker's ops.take(committed) replay stays exact.
            fun statementOrder(chunk: List<PersistentOp>): List<PersistentOp> {
                val ordered = ArrayList<PersistentOp>(chunk.size)
                var i = 0
                while (i < chunk.size) {
                    var j = i
                    while (j < chunk.size && (chunk[j] is PersistentOp.SaveNode || chunk[j] is PersistentOp.SaveEdge)) j++
                    if (j == i) { ordered += chunk[i++]; continue }
                    chunk.subList(i, j).groupBy(::statementOf).values.forEach { ordered += it }
                    i = j
                }
                return ordered
            }

            // Conflict key of an upsert op, null for deletes. reWriteBatchedInserts sends one executeBatch() as
            // multi-row INSERT ... ON CONFLICT DO UPDATE blocks, and a block that hits one row twice fails
            // ("cannot affect row a second time"), so a group is cut before its key repeats. Edge type via
            // edge::class: one serial name per class, so the same row always yields an equal key (UnknownEdge
            // can only over-match, which costs an extra cut, never a missed one).
            fun conflictKey(op: PersistentOp): Any? = when (op) {
                is PersistentOp.SaveNode -> op.id
                is PersistentOp.SaveEdge -> Triple(op.fromId, op.toId, op.edge::class)
                is PersistentOp.DeleteNode, is PersistentOp.DeleteEdge -> null
            }

            // The chunk is the transaction, so a transient abort re-runs only the current chunk; committed
            // chunks are never re-run and `committed` moves only after a successful commit. A failed attempt
            // can leave addBatch() entries queued on a statement, so they're cleared before the next one.
            var committed = 0
            for (chunk in ops.chunked(batchSize)) {
                val ordered = statementOrder(chunk)
                try {
                    retryTransientAbort { try {
                        var i = 0
                        while (i < ordered.size) {
                            val stmt = statementOf(ordered[i])
                            val keys = HashSet<Any>()
                            var j = i
                            while (j < ordered.size && statementOf(ordered[j]) === stmt &&
                                conflictKey(ordered[j]).let { it == null || keys.add(it) }) j++
                            val group = ordered.subList(i, j)
                            if (stmt === upsertHistory) saveHistoryGroup(group)
                            else { group.forEach { bind(it).addBatch() }; stmt.executeBatch() }
                            i = j
                        }
                        conn.commit()
                    } catch (e: Throwable) {
                        conn.rollback()
                        listOf(upsertNode, upsertEdge, delNode, delEdge).forEach { it.clearBatch() }
                        throw e
                    } }
                    committed += chunk.size
                } catch (e: Throwable) {
                    throw PartialBatchFailure(committed, e)
                }
            }
        }
    }

    // Carries how many ops committed (in full chunks) before commitYsqlBatched's failing chunk, so
    // batchTransaction can report it as AbyssError.BatchPartiallyCommitted instead of collapsing it
    // into an opaque Unexpected — the caller needs this count to cache-sync only what actually landed.
    private class PartialBatchFailure(val committedOps: Int, val original: Throwable) : RuntimeException(original)

    private inner class PersistentTransaction : AbyssStoreTransactionLike {
        val ops = mutableListOf<PersistentOp>()
        override fun saveNode(id: NodeId, node: NodeLike<*>, tags: Set<String>) { ops += PersistentOp.SaveNode(id, node, tags) }
        override fun saveEdge(fromId: NodeId, toId: NodeId, edge: EdgeLike<*, *>, tags: Set<String>) { ops += PersistentOp.SaveEdge(fromId, toId, edge, tags) }
        override fun deleteNode(id: NodeId) { ops += PersistentOp.DeleteNode(id) }
        override fun deleteEdge(fromId: NodeId, toId: NodeId, type: String) { ops += PersistentOp.DeleteEdge(fromId, toId, type) }
    }

    companion object {
        private const val RETRY_ATTEMPTS = 3
        private val TRANSIENT_ABORTS = setOf("40001", "40P01")

        fun create(
            ysqlUrl: String,
            ysqlUser: String,
            ysqlPassword: String,
            module: SerializersModule = EmptySerializersModule(),
            ysqlSchema: String = "abyss",
            ysqlMaxPoolSize: Int = 20,
            ysqlLoadBalance: Boolean = true,
            ysqlTopologyKeys: String? = null,
            configure: HikariConfig.() -> Unit = {},
            metrics: YsqlStoreMetrics = YsqlStoreMetrics.NONE,
        ): YugabytePersistentStore {
            val dataSource = HikariDataSource(HikariConfig().apply {
                jdbcUrl         = ysqlUrl
                username        = ysqlUser
                password        = ysqlPassword
                // libs.yugabyte-jdbc is the YugabyteDB smart driver (a pgjdbc fork relocated to
                // com.yugabyte.*, URL scheme jdbc:yugabytedb:). With load-balance=true (below) it
                // learns every tserver from yb_servers() and spreads / fails over connections
                // across live nodes instead of pinning the whole pool to the one host in the URL
                // (connectivity SPOF + query-layer coordination hotspot otherwise). `ysqlUrl` may
                // list several seed hosts: jdbc:yugabytedb://h1:5433,h2:5433,h3:5433/db.
                driverClassName = "com.yugabyte.Driver"
                maximumPoolSize = ysqlMaxPoolSize
                minimumIdle     = ysqlMaxPoolSize
                addDataSourceProperty("prepareThreshold", "1")
                // Lets pgjdbc rewrite addBatch()/executeBatch() calls into one multi-values INSERT
                // wire message (commitYsqlBatched). No-op for commitYsql's plain executeUpdate() loop.
                addDataSourceProperty("reWriteBatchedInserts", "true")
                addDataSourceProperty("load-balance", ysqlLoadBalance.toString())
                // Optional placement filter, e.g. "cloud1.region1.zone1" (comma-separated, ":n" suffix
                // sets fallback priority) — keeps SQL coordinator hops on the near tservers.
                if (ysqlTopologyKeys != null) addDataSourceProperty("topology-keys", ysqlTopologyKeys)
                // Last, so the host overrides any default above (metrics tracker, connectionTimeout, maxLifetime,
                // even maximumPoolSize: the store's dispatcher reads the built pool's size via unwrap).
                configure()
            })
            return YugabytePersistentStore(dataSource, module, ysqlSchema, metrics)
        }
    }
}

// Class -> serial name of every NodeLike subclass in a module.
private class NodeTypeCollector : SerializersModuleCollector {
    val found = mutableMapOf<Class<*>, String>()

    override fun <T : Any> contextual(kClass: KClass<T>, provider: (List<KSerializer<*>>) -> KSerializer<*>) {}

    override fun <Base : Any, Sub : Base> polymorphic(baseClass: KClass<Base>, actualClass: KClass<Sub>, actualSerializer: KSerializer<Sub>) {
        if (baseClass == NodeLike::class) found[actualClass.java] = actualSerializer.descriptor.serialName
    }

    override fun <Base : Any> polymorphicDefaultSerializer(baseClass: KClass<Base>, serializerProvider: (Base) -> SerializationStrategy<Base>?) {}

    override fun <Base : Any> polymorphicDefaultDeserializer(baseClass: KClass<Base>, defaultDeserializerProvider: (String?) -> DeserializationStrategy<out Base>?) {}
}
