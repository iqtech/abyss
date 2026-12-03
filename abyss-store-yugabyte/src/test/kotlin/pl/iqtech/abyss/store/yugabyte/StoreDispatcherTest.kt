package pl.iqtech.abyss.store.yugabyte

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

// Issue commit-cache-divergence-and-pool-sizing, phase #3. JDBC must run on the store's own dispatcher, sized
// to the connection pool, not on the shared Dispatchers.IO where it competes with every other blocking call
// (Hazelcast) for IO's 64 threads. Requires the live YugabyteDB container (localhost:5433).
class StoreDispatcherTest {
    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_dispatch"
    private val module = SerializersModule {
        polymorphic(NodeLike::class) { subclass(YbTestNode::class); subclass(YbHistNode::class) }
        polymorphic(EdgeLike::class) { subclass(YbTestEdge::class) }
    }
    private fun ddl(vararg sql: String) = DriverManager.getConnection(url, "abyss", "abyss").use { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }
    private val stores = mutableListOf<AutoCloseable>()
    private fun store(pool: Int) = YugabytePersistentStore.create(ysqlUrl = url, ysqlUser = "abyss", ysqlPassword = "abyss",
        ysqlSchema = schema, module = module, ysqlMaxPoolSize = pool).also { stores += it }
    private fun nid(u: Uuid) = UuidKeyAdapter.toNodeId(u)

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

    // Fills every Dispatchers.IO slot with a thread-blocking task (the way a Hazelcast call blocks) until released.
    private class SaturatedIo : AutoCloseable {
        private val n = maxOf(64, Runtime.getRuntime().availableProcessors())
        private val release = CountDownLatch(1)
        private val scope = CoroutineScope(Job())
        init {
            val started = CountDownLatch(n)
            repeat(n) { scope.launch(Dispatchers.IO) { started.countDown(); release.await() } }
            check(started.await(10, TimeUnit.SECONDS)) { "blockers did not all start" }
        }
        override fun close() { release.countDown(); scope.cancel() }
    }

    @Test
    fun `T1 every JDBC entry point completes while the shared IO pool is saturated`() = runBlocking {
        val s = store(pool = 8)
        val (a, b, h) = List(3) { Uuid.random() }
        s.transaction {
            saveNode(nid(a), YbTestNode(id = a, name = "a"), setOf("t1-tag"))
            saveNode(nid(b), YbTestNode(id = b, name = "b"), emptySet())
            saveEdge(nid(a), nid(b), YbTestEdge(fromId = a, toId = b, label = "a-b"), emptySet())
            saveNode(nid(h), YbHistNode(id = h, name = "h1"), emptySet())
        }.getOrNull() ?: error("seed failed")
        s.transaction { saveNode(nid(h), YbHistNode(id = h, name = "h2"), emptySet()) }.getOrNull() ?: error("seed failed")

        val checks: List<Pair<String, suspend () -> Boolean>> = listOf(
            "loadNode" to { s.loadNode(nid(a)).getOrNull()?.first == YbTestNode(id = a, name = "a") },
            "loadNodes" to { s.loadNodes(listOf(nid(a), nid(b))).getOrNull()?.size == 2 },
            "loadEdge" to { s.loadEdge(nid(a), nid(b), "yb_test_edge").getOrNull()?.first != null },
            "loadEdges" to { s.loadEdges(nid(a)).getOrNull()?.size == 1 },
            "loadInEdges" to { s.loadInEdges(nid(b)).getOrNull()?.size == 1 },
            "transaction" to { val c = Uuid.random(); s.transaction { saveNode(nid(c), YbTestNode(id = c, name = "c"), emptySet()) }.isRight() },
            "batchTransaction" to { val d = Uuid.random(); s.batchTransaction(10) { saveNode(nid(d), YbTestNode(id = d, name = "d"), emptySet()) }.isRight() },
            "scanNodeIds(tag)" to { s.scanNodeIds("t1-tag", 4).toList() == listOf(nid(a)) },
            "scanNodeIds" to { s.scanNodeIds(null, 4).toList().containsAll(listOf(nid(a), nid(b), nid(h))) },
            "scanEdgeIds" to { s.scanEdgeIds(4).toList() == listOf(nid(a) to nid(b)) },
            "scanNodesOfType" to { s.scanNodesOfType("yb_test_node").getOrNull()!!.toList().map { it.first }.containsAll(listOf(nid(a), nid(b))) },
            "loadNodeHistory" to { s.loadNodeHistory(nid(h), 1, 10).getOrNull()!!.toList().isNotEmpty() },
        )

        // Each call runs in its own job and the deadline waits on await(): a call queued behind the saturated IO
        // pool can't be cancelled out of withContext (it waits for its body), so timing it out inline would hang
        // with the blockers never released. Pending calls are cancelled once IO is free again.
        val calls = CoroutineScope(Job())
        val failed = try {
            SaturatedIo().use {
                val probe = calls.async(Dispatchers.IO) {}
                assertNull(withTimeoutOrNull(300) { probe.await() }, "precondition: shared IO must be saturated")
                checks.mapNotNull { (name, call) ->
                    val d = calls.async { call() }
                    when (withTimeoutOrNull(3_000) { d.await() }) {
                        true -> null
                        false -> "$name (wrong result)"
                        null -> "$name (timed out)"
                    }
                }
            }
        } finally {
            calls.cancel()
        }
        assertEquals(emptyList(), failed, "JDBC entry points that needed a shared IO thread")
    }

    // A pass-through wrapper (the shape a metrics proxy has): a cast to HikariDataSource fails on it, unwrap doesn't.
    private class Wrapped(d: HikariDataSource) : javax.sql.DataSource by d

    @Test
    fun `E pool size resolves through a wrapping DataSource`() {
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = url; username = "abyss"; password = "abyss"; driverClassName = "com.yugabyte.Driver"
            maximumPoolSize = 7; minimumIdle = 1
        })
        val s = YugabytePersistentStore(Wrapped(ds), module, schema)
        try { assertEquals(7, s.poolSize, "dispatcher width must follow the wrapped Hikari pool, not the 64 fallback") }
        finally { ds.close() }
    }

    // ---- M1: measurement, -Pperf only -------------------------------------------------------------------------

    private data class Run(val perSec: Double, val p50Ms: Double, val p99Ms: Double)

    private suspend fun commitRun(s: YugabytePersistentStore, writers: Int, commits: Int): Run {
        val next = AtomicInteger()
        val lat = LongArray(commits)
        val t0 = System.nanoTime()
        withContext(Dispatchers.Default) {
            List(writers) {
                async {
                    while (true) {
                        val i = next.getAndIncrement(); if (i >= commits) break
                        val u = Uuid.random()
                        val st = System.nanoTime()
                        s.transaction { saveNode(nid(u), YbTestNode(id = u, name = "m"), emptySet()) }.getOrNull() ?: error("commit failed")
                        lat[i] = System.nanoTime() - st
                    }
                }
            }.awaitAll()
        }
        val wall = (System.nanoTime() - t0) / 1e9
        lat.sort()
        return Run(commits / wall, lat[commits / 2] / 1e6, lat[(commits * 99) / 100] / 1e6)
    }

    private fun median(runs: List<Run>) = Run(runs.map { it.perSec }.sorted()[runs.size / 2],
        runs.map { it.p50Ms }.sorted()[runs.size / 2], runs.map { it.p99Ms }.sorted()[runs.size / 2])

    private suspend fun scenario(s: YugabytePersistentStore): Run {
        repeat(3) { commitRun(s, 128, 2_000) }
        return median(List(5) { commitRun(s, 128, 2_000) })
    }

    // Stand-in for Hazelcast on the shared IO pool: 64 loops, each a 5 ms thread-blocking call per iteration,
    // re-dispatched every time so they compete for IO threads rather than pinning them.
    // Also counts background iterations per second: when JDBC no longer takes IO slots, the background load runs
    // faster, and that is extra work on the same machine, not something the store does.
    private fun <T> withBackgroundIo(block: suspend () -> T): Pair<T, Double> = runBlocking {
        val stop = AtomicBoolean(false)
        val iterations = AtomicInteger()
        val bg = CoroutineScope(Job())
        repeat(64) { bg.launch(Dispatchers.Default) { while (isActive && !stop.get()) { withContext(Dispatchers.IO) { Thread.sleep(5) }; iterations.incrementAndGet() } } }
        val t0 = System.nanoTime()
        try { block() to iterations.get() / ((System.nanoTime() - t0) / 1e9) } finally { stop.set(true); bg.cancel() }
    }

    @Test
    fun `M1 commit throughput and latency, quiet and with contended shared IO`() {
        if (System.getProperty("perf") == null) return
        val s = store(pool = 20)
        val quiet = runBlocking { scenario(s) }
        val (contended, bgRate) = withBackgroundIo { scenario(s) }
        println("M1 pool=20 writers=128 commits=2000 (median of 5 after 3 warm-ups)")
        println("M1 (a) quiet     : %.0f commits/s  p50 %.2f ms  p99 %.2f ms".format(quiet.perSec, quiet.p50Ms, quiet.p99Ms))
        println("M1 (b) contended : %.0f commits/s  p50 %.2f ms  p99 %.2f ms  background %.0f it/s".format(contended.perSec, contended.p50Ms, contended.p99Ms, bgRate))
    }

    // Phase #4: cost of the YsqlStoreMetrics hook itself. NONE and a counting listener, interleaved in one JVM
    // (3 rounds), so warm-up and machine drift hit both sides alike.
    @Test
    fun `M1d listener overhead, NONE vs counting`() {
        if (System.getProperty("perf") == null) return
        val calls = AtomicInteger()
        val none = store(pool = 20)
        val counting = YugabytePersistentStore.create(ysqlUrl = url, ysqlUser = "abyss", ysqlPassword = "abyss", ysqlSchema = schema,
            module = module, ysqlMaxPoolSize = 20, metrics = object : YsqlStoreMetrics {
                override fun call(op: YsqlOp, queuedNanos: Long, runNanos: Long, failed: Boolean) { calls.incrementAndGet() }
            }).also { stores += it }
        val results = runBlocking { List(3) { listOf(scenario(none), scenario(counting)) } }
        results.forEachIndexed { i, (n, c) ->
            println("M1 (d) round ${i + 1}: NONE %.0f commits/s p50 %.2f p99 %.2f | counting %.0f commits/s p50 %.2f p99 %.2f"
                .format(n.perSec, n.p50Ms, n.p99Ms, c.perSec, c.p50Ms, c.p99Ms))
        }
        println("M1 (d) listener calls: ${calls.get()}")
    }

    @Test
    fun `M1c peak active connections with a pool above 64`() {
        if (System.getProperty("perf") == null) return
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = url; username = "abyss"; password = "abyss"; driverClassName = "com.yugabyte.Driver"
            maximumPoolSize = 100; minimumIdle = 100
        })
        val s = YugabytePersistentStore(ds, module, schema).also { stores += it }
        val peak = AtomicInteger()
        val sampling = AtomicBoolean(true)
        val sampler = Thread { while (sampling.get()) { peak.accumulateAndGet(ds.hikariPoolMXBean.activeConnections, ::maxOf); Thread.sleep(1) } }.apply { start() }
        // 50-node commits hold a connection long enough for 400 concurrent callers to need more than 64 at once.
        val t0 = System.nanoTime()
        runBlocking {
            repeat(3) {
                List(400) {
                    async(Dispatchers.Default) {
                        s.transaction { repeat(50) { val u = Uuid.random(); saveNode(nid(u), YbTestNode(id = u, name = "p"), emptySet()) } }.getOrNull() ?: error("commit failed")
                    }
                }.awaitAll()
            }
        }
        val wall = (System.nanoTime() - t0) / 1e9
        sampling.set(false); sampler.join()
        println("M1 (c) pool=100, 400 concurrent 50-node commits x3: peak active connections = %d, %.0f commits/s".format(peak.get(), 1200 / wall))
    }
}
