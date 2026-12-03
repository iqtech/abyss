package pl.iqtech.abyss.store.yugabyte

import com.zaxxer.hikari.metrics.IMetricsTracker
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.sql.DriverManager
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

// Issue commit-cache-divergence-and-pool-sizing, phase #4 (D1, D2): the configure hook reaches the Hikari pool,
// and every timed JDBC call reports its dispatcher queue wait apart from its run time. Requires the live
// YugabyteDB container (localhost:5433).
class StoreMetricsTest {
    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_smetrics"
    private val module = SerializersModule {
        polymorphic(NodeLike::class) { subclass(YbTestNode::class) }
        polymorphic(EdgeLike::class) { subclass(YbTestEdge::class) }
    }
    private fun ddl(vararg sql: String) = DriverManager.getConnection(url, "abyss", "abyss").use { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }
    private val stores = mutableListOf<AutoCloseable>()
    private fun nid(u: Uuid) = UuidKeyAdapter.toNodeId(u)

    private data class Call(val op: YsqlOp, val queuedNanos: Long, val runNanos: Long, val failed: Boolean)
    private class Recording : YsqlStoreMetrics {
        val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())
        override fun call(op: YsqlOp, queuedNanos: Long, runNanos: Long, failed: Boolean) { calls += Call(op, queuedNanos, runNanos, failed) }
    }

    private fun store(pool: Int, metrics: YsqlStoreMetrics = YsqlStoreMetrics.NONE, configure: com.zaxxer.hikari.HikariConfig.() -> Unit = {}) =
        YugabytePersistentStore.create(ysqlUrl = url, ysqlUser = "abyss", ysqlPassword = "abyss", ysqlSchema = schema,
            module = module, ysqlMaxPoolSize = pool, configure = configure, metrics = metrics).also { stores += it }

    @BeforeTest fun createSchema() = ddl(
        "DROP SCHEMA IF EXISTS $schema CASCADE",
        "CREATE SCHEMA $schema",
        "CREATE TABLE $schema.nodes (LIKE abyss.nodes INCLUDING ALL)",
        "CREATE TABLE $schema.edges (LIKE abyss.edges INCLUDING ALL)",
        "CREATE TABLE $schema.node_history (LIKE abyss.node_history INCLUDING ALL)",
    )

    @AfterTest fun dropSchema() {
        stores.forEach { runCatching { it.close() } }
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    private suspend fun seed(s: YugabytePersistentStore, n: Int): List<Uuid> {
        val ids = List(n) { Uuid.random() }
        s.transaction { ids.forEach { saveNode(nid(it), YbTestNode(id = it, name = "n"), emptySet()) } }.getOrNull() ?: error("seed failed")
        return ids
    }

    @Test
    fun `C1 configure runs last and reaches the pool`() = runBlocking {
        val acquired = AtomicInteger()
        val tracker = MetricsTrackerFactory { _, _ -> object : IMetricsTracker { override fun recordConnectionAcquiredNanos(elapsedAcquiredNanos: Long) { acquired.incrementAndGet() } } }
        val s = store(pool = 2, configure = { maximumPoolSize = 3; minimumIdle = 1; metricsTrackerFactory = tracker })
        assertEquals(3, s.poolSize, "configure's maximumPoolSize must win over ysqlMaxPoolSize, and the dispatcher must follow it")
        s.loadNode(nid(Uuid.random()))
        assertTrue(acquired.get() >= 1, "configure's metrics tracker must be installed on the pool")
    }

    @Test
    fun `S1 each timed entry point reports one call with its op`() = runBlocking {
        val m = Recording()
        val s = store(pool = 2, metrics = m)
        val ids = seed(s, 3)
        m.calls.clear()
        s.loadNode(nid(ids[0]))
        s.loadNodes(ids.map(::nid))
        s.loadEdge(nid(ids[0]), nid(ids[1]), "yb_test_edge")
        s.loadEdges(nid(ids[0]))
        s.loadInEdges(nid(ids[1]))
        s.transaction { saveNode(nid(ids[2]), YbTestNode(id = ids[2], name = "u"), emptySet()) }
        s.batchTransaction(10) { saveNode(nid(ids[1]), YbTestNode(id = ids[1], name = "u"), emptySet()) }
        assertEquals(listOf(YsqlOp.LOAD_NODE, YsqlOp.LOAD_NODES, YsqlOp.LOAD_EDGE, YsqlOp.LOAD_EDGES, YsqlOp.LOAD_IN_EDGES, YsqlOp.COMMIT, YsqlOp.COMMIT_BATCH),
            m.calls.map { it.op })
        assertTrue(m.calls.all { it.runNanos > 0 && it.queuedNanos >= 0 && !it.failed }, "${m.calls}")
    }

    @Test
    fun `S2 queue wait is reported apart from run time`() = runBlocking {
        val m = Recording()
        val s = store(pool = 1, metrics = m)
        val ids = seed(s, 32).map(::nid)
        m.calls.clear()
        List(25) { async(Dispatchers.Default) { s.loadNodes(ids) } }.awaitAll()
        assertEquals(25, m.calls.size)
        // One connection: at least one call waited for at least one other call's whole run.
        assertTrue(m.calls.maxOf { it.queuedNanos } >= m.calls.minOf { it.runNanos },
            "max queued ${m.calls.maxOf { it.queuedNanos }} ns < min run ${m.calls.minOf { it.runNanos }} ns")
    }

    @Test
    fun `S3 a failing JDBC call reports failed`() = runBlocking {
        val m = Recording()
        val s = store(pool = 1, metrics = m)
        ddl("DROP TABLE $schema.nodes")
        val r = s.loadNode(nid(Uuid.random()))
        assertTrue(r.isLeft(), "$r")
        assertEquals(listOf(Call(YsqlOp.LOAD_NODE, 0, 0, true)).map { it.op to it.failed }, m.calls.map { it.op to it.failed })
    }

    @Test
    fun `S4 a throwing listener never fails the call`() = runBlocking {
        val s = store(pool = 1, metrics = object : YsqlStoreMetrics {
            override fun call(op: YsqlOp, queuedNanos: Long, runNanos: Long, failed: Boolean) = throw IllegalStateException("listener boom")
        })
        val id = seed(s, 1).single()
        assertEquals(YbTestNode(id = id, name = "n"), s.loadNode(nid(id)).getOrNull()?.first)
    }
}
