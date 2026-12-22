package pl.iqtech.abyss.store.yugabyte

import com.hazelcast.config.Config
import com.hazelcast.core.Hazelcast
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.dsl.AbyssTransactionLike
import pl.iqtech.abyss.graph.AbyssGraphSchema
import pl.iqtech.abyss.graph.registerAbyssSerializers
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.HeaderlessKeyAdapter
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.TypeTag
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable @SerialName("mesk_node") @TypeTag(1)
data class MeskNode(
    override val id: Uuid,
    override val createdAt: Instant = Instant.fromEpochSeconds(0),
    override val updatedAt: Instant = Instant.fromEpochSeconds(0),
) : NodeLike<Uuid>

@Serializable @SerialName("mesk_edge") @TypeTag(1)
data class MeskEdge(
    override val fromId: Uuid,
    override val toId: Uuid,
    override val createdAt: Instant = Instant.fromEpochSeconds(0),
    override val updatedAt: Instant = Instant.fromEpochSeconds(0),
    val label: String,
) : EdgeLike<Uuid, Uuid>

// flow modifyedge-same-key-delete-insert, end to end: modifyEdge on the graph, through the worker, to the SQL
// statements the real store runs. Rounds are executeBatch/executeUpdate calls, counted by proxying the store's
// DataSource as in BatchStatementGroupingTest. Requires the live YugabyteDB container.
class ModifyEdgeSameKeyStoreTest {

    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_modifyedge"

    private val module = SerializersModule {
        polymorphic(NodeLike::class) { subclass(MeskNode::class) }
        polymorphic(EdgeLike::class) { subclass(MeskEdge::class) }
    }

    private fun <T> conn(block: (Connection) -> T): T = DriverManager.getConnection(url, "abyss", "abyss").use(block)
    private fun ddl(vararg sql: String) = conn { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }

    private val rounds = AtomicInteger()

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T : Any> proxy(target: T, crossinline after: (Method, Any?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args ->
            val r = try { m.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
            after(m, r)
        } as T

    private fun counted(ds: DataSource): DataSource = proxy(ds) { m, r -> if (m.name == "getConnection") counted(r as Connection) else r }
    private fun counted(c: Connection): Connection = proxy(c) { m, r -> if (m.name == "prepareStatement") counted(r as PreparedStatement) else r }
    private fun counted(s: PreparedStatement): PreparedStatement = proxy(s) { m, r ->
        if (m.name == "executeBatch" || m.name == "executeUpdate") rounds.incrementAndGet()
        r
    }

    private val pool by lazy {
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url; username = "abyss"; password = "abyss"; driverClassName = "com.yugabyte.Driver"
            maximumPoolSize = 2; minimumIdle = 2
            addDataSourceProperty("prepareThreshold", "1")
            addDataSourceProperty("reWriteBatchedInserts", "true")
        })
    }
    private val store by lazy { YugabytePersistentStore(counted(pool), module, schema) }
    private val hz by lazy {
        System.setProperty("hazelcast.logging.type", "none")
        Hazelcast.newHazelcastInstance(Config().setClusterName("mesk-${Uuid.random()}").registerAbyssSerializers(HeaderlessKeyAdapter(UuidKeyAdapter), module))
    }
    private val g by lazy { AbyssGraphSchema(UuidKeyAdapter, hz, "mesk-nodes", "mesk-edges", persistentStore = store, module = module) }

    // A chain of 8 nodes and 7 edges, e0..e6, each edge tagged "seed".
    private val ids = List(8) { Uuid.random() }

    @BeforeTest fun seed() = runBlocking<Unit> {
        ddl(
            "DROP SCHEMA IF EXISTS $schema CASCADE",
            "CREATE SCHEMA $schema",
            "CREATE TABLE $schema.nodes (LIKE abyss.nodes INCLUDING ALL)",
            "CREATE TABLE $schema.edges (LIKE abyss.edges INCLUDING ALL)",
            "CREATE TABLE $schema.node_history (LIKE abyss.node_history INCLUDING ALL)",
        )
        val seeded = g.transaction {
            ids.forEach { addNode(MeskNode(it)) }
            repeat(7) { addEdge(MeskEdge(ids[it], ids[it + 1], label = "e$it"), tags = setOf("seed")) }
        }
        assertEquals(null, seeded.leftOrNull()?.toString(), "seed failed")
    }

    @AfterTest fun dropSchema() {
        hz.shutdown()
        store.close()
        pool.close()   // the proxy isn't Closeable, so store.close() can't reach the pool
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    private suspend fun AbyssTransactionLike<Uuid>.relabel(i: Int, tags: Set<String> = emptySet()) =
        modifyEdge(ids[i], ids[i + 1], "mesk_edge", tags) { (it as MeskEdge).copy(label = "m$i") }

    // label -> tags of every edge row.
    @Suppress("UNCHECKED_CAST")
    private fun rows(): Map<String, Set<String>> = conn { c ->
        c.createStatement().use { s ->
            s.executeQuery("SELECT data->>'label', tags FROM $schema.edges").use { rs ->
                buildMap { while (rs.next()) put(rs.getString(1), (rs.getArray(2).array as Array<String>).toSet()) }
            }
        }
    }

    @Test fun `1 seven same-key modifies in one chunk - 1 round`() = runBlocking<Unit> {
        rounds.set(0)
        val result = g.batchTransaction(batchSize = 1000) { repeat(7) { relabel(it) } }

        assertEquals(null, result.leftOrNull()?.toString(), "commit failed")
        assertEquals(List(7) { "m$it" }.toSet(), rows().keys, "every edge carries its new value")
        assertEquals(1, rounds.get(), "rounds")
    }

    @Test fun `2 one same-key modify in a transaction - 1 round`() = runBlocking<Unit> {
        rounds.set(0)
        val result = g.transaction { relabel(3) }

        assertEquals(null, result.leftOrNull()?.toString(), "commit failed")
        assertEquals(setOf("e0", "e1", "e2", "m3", "e4", "e5", "e6"), rows().keys)
        assertEquals(1, rounds.get(), "rounds")
    }

    @Test fun `3 a value edit without tags keeps the edge's tags`() = runBlocking<Unit> {
        assertEquals(null, g.transaction { relabel(2) }.leftOrNull()?.toString(), "commit failed")

        assertEquals(setOf("seed"), rows()["m2"])
    }

    @Test fun `4 tags given to a same-key modify are added to the edge's tags`() = runBlocking<Unit> {
        assertEquals(null, g.transaction { relabel(5, tags = setOf("extra")) }.leftOrNull()?.toString(), "commit failed")

        assertEquals(setOf("seed", "extra"), rows()["m5"])
        assertEquals(setOf("seed"), rows()["e4"], "neighbouring edge untouched")
    }

    // Green before and after: a retarget is a new key, so the old row goes and its tags with it.
    @Test fun `5 a retarget still deletes the old row - 2 rounds`() = runBlocking<Unit> {
        rounds.set(0)
        val result = g.transaction { modifyEdge(ids[6], ids[7], "mesk_edge") { (it as MeskEdge).copy(toId = ids[0], label = "moved") } }

        assertEquals(null, result.leftOrNull()?.toString(), "commit failed")
        assertEquals(setOf("e0", "e1", "e2", "e3", "e4", "e5", "moved"), rows().keys)
        assertEquals(emptySet(), rows()["moved"])
        assertEquals(2, rounds.get(), "rounds")
    }

    // -Pperf: a modify's cost through the graph, median of 5 rounds after a warm-up. The retarget is the control:
    // it still needs its delete, so it must not move. It runs first, so both
    // shapes reach it in the same state: run last, it measured 10% slower on the fix, run first 0%.
    @Test fun `6 cost of a same-key modify and of a retarget, batched and single`() = runBlocking<Unit> {
        if (System.getProperty("perf") == null) return@runBlocking
        val n = 1_001
        val singles = 301
        val from = List(n) { Uuid.random() }
        val to = List(n) { Uuid.random() }
        val other = List(n) { Uuid.random() }
        suspend fun commit(batch: Boolean, block: suspend AbyssTransactionLike<Uuid>.() -> Unit) = assertEquals(null,
            (if (batch) g.batchTransaction(1000, block = block) else g.transaction(block = block)).leftOrNull()?.toString())
        commit(true) {
            (from + to + other).forEach { addNode(MeskNode(it)) }
            repeat(n) { addEdge(MeskEdge(from[it], to[it], label = "p$it"), tags = setOf("seed")) }
        }
        suspend fun timed(ops: Int, name: String, round: suspend (Int) -> Unit) {
            val ms = (0..5).map { r -> val t = System.nanoTime(); round(r); (System.nanoTime() - t) / 1e6 }.drop(1).sorted()
            println("PERF %-16s %8.0f ms  %7.0f ops/s  (min %.0f, max %.0f)".format(name, ms[2], ops / ms[2] * 1000, ms[0], ms[4]))
        }

        // Even rounds move to -> other, odd rounds move back, so every round retargets existing edges.
        timed(n, "batch_retarget") { r ->
            val (src, dst) = if (r % 2 == 0) to to other else other to to
            commit(true) { repeat(n) { i -> modifyEdge(from[i], src[i], "mesk_edge") { (it as MeskEdge).copy(toId = dst[i], label = "r$r-$i") } } }
        }
        assertEquals((0 until n).map { "r5-$it" }.toSet(), rows().keys.filter { it.startsWith("r") }.toSet(), "the last round landed on every edge")
        timed(n, "batch_same_key") { r -> commit(true) { repeat(n) { i -> modifyEdge(from[i], to[i], "mesk_edge") { (it as MeskEdge).copy(label = "b$r-$i") } } } }
        timed(singles, "single_same_key") { r -> repeat(singles) { i -> commit(false) { modifyEdge(from[i], to[i], "mesk_edge") { (it as MeskEdge).copy(label = "s$r-$i") } } } }
    }
}
