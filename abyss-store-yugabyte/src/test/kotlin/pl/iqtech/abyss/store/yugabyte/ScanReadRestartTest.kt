package pl.iqtech.abyss.store.yugabyte

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeLike
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// flow scannodesoftype-read-restart: a read whose rows already reached the client can't be restarted
// by YSQL. A write committed mid-scan to a tablet the scan hasn't reached yet must not fail the scan.
// `nodes` and `edges` are split into 3 tablets: abyss.nodes in abyss_test_graph is 1 tablet, where
// this can't happen (probes/idxprobe.sh: base 1 tablet passes, base 3 fails). One probe per scan type.
// Requires the live YugabyteDB container.
class ScanReadRestartTest {

    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_scanrestart"
    private val hot = 60_001     // yb_test_node, tag 'hot': ~1.8 MB of ids, far past the YSQL output buffer
    private val cold = 3_001     // a second type, so the type and tag scans really select
    private val edgeCount = 60_001

    private val module = SerializersModule {
        polymorphic(NodeLike::class) { subclass(YbTestNode::class) }
        polymorphic(EdgeLike::class) { subclass(YbTestEdge::class) }
    }

    private fun <T> conn(block: (Connection) -> T): T = DriverManager.getConnection(url, "abyss", "abyss").use(block)
    private fun ddl(vararg sql: String) = conn { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }

    @BeforeTest fun createSchema() = ddl(
        "DROP SCHEMA IF EXISTS $schema CASCADE",
        "CREATE SCHEMA $schema",
        "CREATE TABLE $schema.nodes (LIKE abyss.nodes INCLUDING ALL) SPLIT INTO 3 TABLETS",
        "CREATE TABLE $schema.edges (LIKE abyss.edges INCLUDING ALL) SPLIT INTO 3 TABLETS",
        "CREATE TABLE $schema.node_history (LIKE abyss.node_history INCLUDING ALL)",
        seedNodes("yb_test_node", "hot", hot),
        seedNodes("yb_other_node", "cold", cold),
        "INSERT INTO $schema.edges (from_id, to_id, type, data, tags, created_at, updated_at) " +
            "SELECT uuid_send(gen_random_uuid()), uuid_send(gen_random_uuid()), 'yb_test_edge', '{}'::jsonb, '{}', now(), now() " +
            "FROM generate_series(1, $edgeCount)",
    )

    private fun seedNodes(type: String, tag: String, n: Int) =
        "INSERT INTO $schema.nodes (id, type, data, tags, created_at, updated_at) " +
            "SELECT uuid_send(u), '$type', jsonb_build_object('type', '$type', 'id', u::text, 'name', 'orig'), ARRAY['$tag'], now(), now() " +
            "FROM (SELECT gen_random_uuid() AS u FROM generate_series(1, $n)) s"

    private val store by lazy {
        YugabytePersistentStore.create(ysqlUrl = url, ysqlUser = "abyss", ysqlPassword = "abyss", ysqlSchema = schema, module = module, ysqlMaxPoolSize = 4)
    }

    @AfterTest fun dropSchema() {
        store.close()
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    // Precondition: a 1-tablet table would make every probe a false green.
    private fun assertThreeTablets(table: String) = assertEquals(3, conn { c ->
        c.createStatement().use { s ->
            s.executeQuery("SELECT num_tablets FROM yb_table_properties('$schema.$table'::regclass)").let { it.next(); it.getInt(1) }
        }
    }, "$schema.$table tablets")

    private fun pickKeys(table: String, keyCol: String, n: Int, where: String = "true"): List<ByteArray> = conn { c ->
        c.createStatement().use { s ->
            val rs = s.executeQuery("SELECT $keyCol FROM $schema.$table WHERE $where ORDER BY random() LIMIT $n")
            buildList { while (rs.next()) add(rs.getBytes(1)) }
        }
    }

    private fun bumpNames(ids: List<ByteArray>) = conn { c ->
        c.prepareStatement("UPDATE $schema.nodes SET data = jsonb_set(data, '{name}', '\"bumped\"') WHERE id = ANY(?)").use { st ->
            st.setArray(1, c.createArrayOf("bytea", ids.toTypedArray()))
            assertEquals(ids.size, st.executeUpdate(), "bumped rows")
        }
    }

    // Autocommit-on scans pull their whole result inside executeQuery, so a write from the collector
    // lands after the server is done. Instead a writer commits single-row updates of `data` on its own
    // connection for as long as `block` runs, starting before it.
    private suspend fun <T> underWrites(table: String, keyCol: String, block: suspend () -> T): T = coroutineScope {
        val keys = pickKeys(table, keyCol, 301)
        val stop = AtomicBoolean(false)
        val started = CompletableDeferred<Unit>()
        val writer = launch(Dispatchers.IO) {
            conn { c ->
                c.prepareStatement("UPDATE $schema.$table SET data = data || jsonb_build_object('w', random()) WHERE $keyCol = ?").use { st ->
                    var i = 0
                    while (!stop.get()) {
                        st.setBytes(1, keys[i++ % keys.size])
                        st.executeUpdate()
                        started.complete(Unit)
                    }
                }
            }
        }
        started.await()
        try { block() } finally { stop.set(true); writer.join() }
    }

    // ── 1: scanNodesOfType, streamed cursor, deterministic write at row 100 ─────────────────────────

    // 301 spread ids bumped mid-scan: the scan must complete, return every hot node, and read none of
    // them as "bumped" (one snapshot, taken before the write).
    @Test fun `1 scanNodesOfType - write at row 100 - completes on one snapshot`() = runBlocking<Unit> {
        assertThreeTablets("nodes")
        val ids = pickKeys("nodes", "id", 301, where = "type = 'yb_test_node'")
        val seen = mutableListOf<YbTestNode>()
        val flow = store.scanNodesOfType("yb_test_node").getOrNull() ?: error("scanNodesOfType is Left")

        val err = runCatching {
            flow.collectIndexed { i, (_, node) ->
                if (i == 100) bumpNames(ids)
                seen += node as YbTestNode
            }
        }.exceptionOrNull()

        assertNull(err, "scan failed after the mid-scan write: $err")
        val dupes = seen.groupBy { it.id }.filterValues { it.size > 1 }
        assertEquals(hot, seen.size,
            "rows: ${seen.size}, distinct ids: ${seen.map { it.id }.toSet().size}, duplicated ids: ${dupes.size}, " +
                "copies per dup: ${dupes.values.groupingBy { it.size }.eachCount()}, " +
                "dup names: ${dupes.values.flatten().groupingBy { it.name }.eachCount()}, " +
                "first dup at rows: ${dupes.keys.take(3).map { id -> seen.indices.filter { seen[it].id == id } }}")
        assertEquals(0, seen.count { it.name == "bumped" }, "rows written after the snapshot")
    }

    // ── 2: scanNodeIds(tag), GIN query, autocommit on ───────────────────────────────────────────────

    @Test fun `2 scanNodeIds by tag - under concurrent writes - completes with every hot id`() = runBlocking<Unit> {
        assertThreeTablets("nodes")
        val result = runCatching { underWrites("nodes", "id") { store.scanNodeIds("hot", 1).toList() } }

        assertNull(result.exceptionOrNull(), "scan failed under concurrent writes: ${result.exceptionOrNull()}")
        assertEquals(hot, result.getOrThrow().size)
    }

    // ── 3: scanNodeIds(null), yb_hash_code fan-out, one range over all 3 tablets ────────────────────

    @Test fun `3 scanNodeIds fan-out parallelism 1 - under concurrent writes - completes with every id`() = runBlocking<Unit> {
        assertThreeTablets("nodes")
        val result = runCatching { underWrites("nodes", "id") { store.scanNodeIds(null, 1).toList() } }

        assertNull(result.exceptionOrNull(), "scan failed under concurrent writes: ${result.exceptionOrNull()}")
        assertEquals(hot + cold, result.getOrThrow().size)
    }

    // ── 4: scanEdgeIds, yb_hash_code fan-out, one range over all 3 tablets ──────────────────────────

    @Test fun `4 scanEdgeIds parallelism 1 - under concurrent writes - completes with every edge`() = runBlocking<Unit> {
        assertThreeTablets("edges")
        val result = runCatching { underWrites("edges", "from_id") { store.scanEdgeIds(1).toList() } }

        assertNull(result.exceptionOrNull(), "scan failed under concurrent writes: ${result.exceptionOrNull()}")
        assertEquals(edgeCount, result.getOrThrow().size)
    }
}
