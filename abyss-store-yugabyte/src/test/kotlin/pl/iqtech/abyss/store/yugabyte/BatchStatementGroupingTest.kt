package pl.iqtech.abyss.store.yugabyte

import arrow.core.Either
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreTransactionLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

// flow batch-partition-node-and-edge-saves: commitYsqlBatched runs one round trip (executeBatch, or
// executeUpdate for a history group) per group of consecutive same-statement ops. A run of saves must be
// grouped by statement, node and edge alike, or the ingest shape S E S E costs a round trip per op
// (perf probe: 498 vs 7712 ops/s). Rounds are counted by proxying the store's DataSource down to its
// PreparedStatements. Requires the live YugabyteDB container.
class BatchStatementGroupingTest {

    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_batchgroup"

    private val module = SerializersModule {
        polymorphic(NodeLike::class) { subclass(YbHistNode::class); subclass(YbTestNode::class) }
        polymorphic(EdgeLike::class) { subclass(YbTestEdge::class) }
    }

    private fun <T> conn(block: (Connection) -> T): T = DriverManager.getConnection(url, "abyss", "abyss").use(block)
    private fun ddl(vararg sql: String) = conn { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }

    @BeforeTest fun createSchema() = ddl(
        "DROP SCHEMA IF EXISTS $schema CASCADE",
        "CREATE SCHEMA $schema",
        "CREATE TABLE $schema.nodes (LIKE abyss.nodes INCLUDING ALL)",
        "CREATE TABLE $schema.edges (LIKE abyss.edges INCLUDING ALL)",
        "CREATE TABLE $schema.node_history (LIKE abyss.node_history INCLUDING ALL)",
    )

    // ── round counting ──────────────────────────────────────────────────────────────────────────────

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

    // Production settings that matter for batching (create(): reWriteBatchedInserts, prepareThreshold).
    private val pool by lazy {
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url; username = "abyss"; password = "abyss"; driverClassName = "com.yugabyte.Driver"
            maximumPoolSize = 2; minimumIdle = 2
            addDataSourceProperty("prepareThreshold", "1")
            addDataSourceProperty("reWriteBatchedInserts", "true")
        })
    }
    private val store by lazy { YugabytePersistentStore(counted(pool), module, schema) }

    @AfterTest fun dropSchema() {
        store.close()
        pool.close()   // the proxy isn't Closeable, so store.close() can't reach the pool
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    private fun ok(result: Either<AbyssError, *>) = assertEquals(null, result.leftOrNull()?.toString(), "commit failed")

    // Rounds of one batchTransaction, nothing else counted.
    private suspend fun roundsOf(batchSize: Int, block: suspend AbyssStoreTransactionLike.() -> Unit): Int {
        rounds.set(0)
        ok(store.batchTransaction(batchSize, block))
        return rounds.get()
    }

    private fun nid(u: Uuid) = UuidKeyAdapter.toNodeId(u)
    private fun AbyssStoreTransactionLike.saveH(id: Uuid, name: String) = saveNode(nid(id), YbHistNode(id = id, name = name), emptySet())
    private fun AbyssStoreTransactionLike.saveP(id: Uuid, name: String) = saveNode(nid(id), YbTestNode(id = id, name = name), emptySet())
    private fun AbyssStoreTransactionLike.edge(from: Uuid, to: Uuid, label: String) =
        saveEdge(nid(from), nid(to), YbTestEdge(fromId = from, toId = to, label = label), emptySet())

    private fun <T> column(query: String, ids: List<Uuid>, read: (ResultSet) -> T): List<T> = conn { c ->
        c.prepareStatement(query).use { st ->
            ids.forEachIndexed { i, id -> st.setBytes(i + 1, nid(id).bytes) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(read(rs)) } }
        }
    }
    private fun count(query: String) = column(query, emptyList()) { it.getLong(1) }.single()
    private fun version(id: Uuid) = column("SELECT version FROM $schema.nodes WHERE id = ?", listOf(id)) { it.getLong(1) }.single()
    private fun historyNames(id: Uuid) = column("SELECT data->>'name' FROM $schema.node_history WHERE node_id = ? ORDER BY version", listOf(id)) { it.getString(1) }
    private fun historyCount(id: Uuid) = column("SELECT count(*) FROM $schema.node_history WHERE node_id = ?", listOf(id)) { it.getLong(1) }.single()
    private fun nodeName(id: Uuid) = column("SELECT data->>'name' FROM $schema.nodes WHERE id = ?", listOf(id)) { it.getString(1) }.single()
    private fun edgeLabels(from: Uuid, to: Uuid) =
        column("SELECT data->>'label' FROM $schema.edges WHERE from_id = ? AND to_id = ?", listOf(from, to)) { it.getString(1) }

    // ── 1-3: round trips per chunk ──────────────────────────────────────────────────────────────────

    // The ingest shape: one node save and one edge save per event. Today 14 rounds, one per op.
    @Test fun `1 seven alternating node and edge saves in one chunk - 2 rounds`() = runBlocking<Unit> {
        val ids = List(8) { Uuid.random() }
        val r = roundsOf(batchSize = 1000) { (0 until 7).forEach { i -> saveP(ids[i], "n$i"); edge(ids[i], ids[i + 1], "e$i") } }

        assertEquals(2, r, "rounds")
        assertEquals(7L, count("SELECT count(*) FROM $schema.nodes"))
        assertEquals(7L, count("SELECT count(*) FROM $schema.edges"))
    }

    // Three statements interleaved, h e p e h e p e h: one round each (history is one multi-row
    // executeUpdate). Today 9.
    @Test fun `2 history, plain and edge saves interleaved, 9 ops - 3 rounds`() = runBlocking<Unit> {
        val ids = List(10) { Uuid.random() }
        val r = roundsOf(batchSize = 1000) {
            (0 until 9).forEach { i ->
                when {
                    i % 2 == 1 -> edge(ids[i], ids[i + 1], "e$i")
                    i % 4 == 0 -> saveH(ids[i], "h$i")
                    else -> saveP(ids[i], "p$i")
                }
            }
        }

        assertEquals(3, r, "rounds")
        assertEquals(5L, count("SELECT count(*) FROM $schema.nodes"))
        assertEquals(3L, count("SELECT count(*) FROM $schema.node_history"))
        assertEquals(4L, count("SELECT count(*) FROM $schema.edges"))
    }

    // A delete stays in place as a run boundary: [S S][E E] D [S][E]. Today 7.
    @Test fun `3 a node delete splits the run, S E S E D S E - 5 rounds`() = runBlocking<Unit> {
        val (a, b, c, d) = List(4) { Uuid.random() }
        val r = roundsOf(batchSize = 1000) {
            saveP(a, "a"); edge(a, b, "ab"); saveP(b, "b"); edge(b, c, "bc")
            deleteNode(nid(a))
            saveP(c, "c"); edge(c, d, "cd")
        }

        assertEquals(5, r, "rounds")
        assertEquals(2L, count("SELECT count(*) FROM $schema.nodes"))
    }

    // ── 4: per-row order across the regrouping ──────────────────────────────────────────────────────

    // x is saved, deleted and re-saved around the delete boundary; edge a->b is written twice inside one
    // run, so its group has to cut on the repeated key and keep the second write; p and q are plain.
    @Test fun `4 mixed chunk with a delete and a repeated edge key keeps per-row order`() = runBlocking<Unit> {
        val (x, p, q) = List(3) { Uuid.random() }
        val (a, b, c, d) = List(4) { Uuid.random() }
        ok(store.batchTransaction(16) {
            saveH(x, "old"); edge(a, b, "first"); saveP(p, "p"); edge(a, b, "second")
            deleteNode(nid(x))
            saveH(x, "new"); edge(c, d, "cd"); saveP(q, "q")
        })

        assertEquals(1L, version(x), "x re-created after the delete")
        assertEquals(listOf("new"), historyNames(x))
        assertEquals("new", nodeName(x))
        assertEquals(listOf("second"), edgeLabels(a, b), "last write to a->b wins")
        assertEquals(listOf("cd"), edgeLabels(c, d))
        assertEquals(listOf("p", "q"), listOf(p, q).map(::nodeName))
        assertEquals(listOf(0L, 0L), listOf(p, q).map(::historyCount), "plain saves took the plain statement")
    }
}
