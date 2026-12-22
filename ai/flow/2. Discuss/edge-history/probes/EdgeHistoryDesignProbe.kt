package pl.iqtech.abyss.store.yugabyte

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.sql.Connection
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.uuid.Uuid

// The same type as YbHistNode, as a pod from before the annotation knows it.
@Serializable @SerialName("yb_hist_node")
data class PreAnnotationNode(
    override val id: Uuid,
    override val createdAt: Instant = Instant.fromEpochSeconds(0),
    override val updatedAt: Instant = Instant.fromEpochSeconds(0),
    val name: String,
) : NodeLike<Uuid>

class EdgeHistoryDesignProbe {
    private val url = "jdbc:yugabytedb://localhost:5433/abyss_test_graph"
    private val schema = "abyss_ehdesign"
    private fun <T> conn(block: (Connection) -> T): T = DriverManager.getConnection(url, "abyss", "abyss").use(block)
    private fun ddl(vararg sql: String) = conn { c -> c.createStatement().use { s -> sql.forEach(s::execute) } }
    private fun rows(sql: String): List<String> = conn { c -> c.createStatement().use { s -> s.executeQuery(sql).use { rs ->
        buildList { while (rs.next()) add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it) ?: "null" }) } } } }

    // 1. Shipped node path: a new pod records history, an old pod deletes, the new pod re-creates.
    @Test fun `rolling deploy that adds the annotation`() = runBlocking<Unit> {
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE", "CREATE SCHEMA $schema",
            "CREATE TABLE $schema.nodes (LIKE abyss.nodes INCLUDING ALL)",
            "CREATE TABLE $schema.edges (LIKE abyss.edges INCLUDING ALL)",
            "CREATE TABLE $schema.node_history (LIKE abyss.node_history INCLUDING ALL)")
        fun store(m: SerializersModule) = YugabytePersistentStore.create(url, "abyss", "abyss", m, schema, ysqlMaxPoolSize = 2)
        val newPod = store(SerializersModule { polymorphic(NodeLike::class) { subclass(YbHistNode::class) } })
        val oldPod = store(SerializersModule { polymorphic(NodeLike::class) { subclass(PreAnnotationNode::class) } })
        try {
            val id = Uuid.random()
            val nid = UuidKeyAdapter.toNodeId(id)
            suspend fun save(n: String) = newPod.transaction { saveNode(nid, YbHistNode(id = id, name = n), emptySet()) }
            repeat(3) { println("PROBE save before-$it: ${save("before-$it")}") }
            println("PROBE old pod delete: ${oldPod.transaction { deleteNode(nid) }}")
            println("PROBE nodes left ${rows("SELECT count(*) FROM $schema.nodes")}, history left ${rows("SELECT version, data->>'name' FROM $schema.node_history ORDER BY version")}")
            repeat(5) { println("PROBE save after-$it: ${save("after-$it").fold({ e -> "LEFT " + e.toString().take(170).replace('\n', ' ') }, { "ok" })}") }
            println("PROBE nodes now ${rows("SELECT version, data->>'name' FROM $schema.nodes")}")
        } finally { newPod.close(); oldPod.close(); ddl("DROP SCHEMA IF EXISTS $schema CASCADE") }
    }

    // 2. Edge history with the first version seeded from the clock instead of 1: the same sequence, and its cost.
    private val conflict = "ON CONFLICT (from_id, to_id, type) DO UPDATE SET data = EXCLUDED.data, " +
        "tags = ARRAY(SELECT DISTINCT UNNEST(e.tags || EXCLUDED.tags)), updated_at = EXCLUDED.updated_at, version = e.version + 1"
    private fun multirow(v: String) =
        "WITH input AS (SELECT * FROM unnest(?::bytea[], ?::bytea[], ?::text[], ?::text[], ?::text[], ?::timestamptz[], ?::timestamptz[]) " +
        "AS r(from_id, to_id, type, data, tags, created_at, updated_at)), " +
        "u AS (INSERT INTO $schema.e_$v AS e (from_id, to_id, type, data, tags, created_at, updated_at) " +
        "SELECT from_id, to_id, type, data::jsonb, tags::text[], created_at, updated_at FROM input $conflict " +
        "RETURNING from_id, to_id, type, version, data, updated_at) " +
        "INSERT INTO $schema.h_$v (from_id, to_id, type, version, data, updated_at) SELECT from_id, to_id, type, version, data, updated_at FROM u"

    private fun save(c: Connection, sql: String, ks: List<Pair<ByteArray, ByteArray>>, label: String) = c.prepareStatement(sql).use { st ->
        val now = java.time.Instant.now().toString()
        st.setArray(1, c.createArrayOf("bytea", ks.map { it.first }.toTypedArray()))
        st.setArray(2, c.createArrayOf("bytea", ks.map { it.second }.toTypedArray()))
        st.setArray(3, c.createArrayOf("text", Array(ks.size) { "t" }))
        st.setArray(4, c.createArrayOf("text", Array(ks.size) { """{"type":"t","label":"$label${"x".repeat(120)}"}""" }))
        st.setArray(5, c.createArrayOf("text", Array(ks.size) { "{}" }))
        st.setArray(6, c.createArrayOf("timestamptz", Array(ks.size) { now }))
        st.setArray(7, c.createArrayOf("timestamptz", Array(ks.size) { now }))
        st.executeUpdate(); c.commit()
    }

    @Test fun `clock-seeded version - orphans and cost`() {
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE", "CREATE SCHEMA $schema")
        for (v in listOf("one", "clock")) ddl(
            "CREATE TABLE $schema.e_$v (LIKE abyss.edges INCLUDING ALL)",
            "ALTER TABLE $schema.e_$v ADD COLUMN version BIGINT NOT NULL DEFAULT 1",
            "CREATE TABLE $schema.h_$v (from_id BYTEA NOT NULL, to_id BYTEA NOT NULL, type TEXT NOT NULL, version BIGINT NOT NULL, " +
                "data JSONB NOT NULL, updated_at TIMESTAMPTZ NOT NULL, PRIMARY KEY ((from_id, to_id, type) HASH, version ASC))")
        ddl("ALTER TABLE $schema.e_clock ALTER COLUMN version SET DEFAULT (extract(epoch FROM clock_timestamp()) * 1000000)::bigint")
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = "$url?load-balance=false"; username = "abyss"; password = "abyss"; maximumPoolSize = 1
            addDataSourceProperty("prepareThreshold", "1")
        }).use { pool -> pool.connection.use { c ->
            c.autoCommit = false
            fun bytes() = Random.nextBytes(16)
            for (v in listOf("one", "clock")) {
                val k = listOf(bytes() to bytes())
                repeat(3) { save(c, multirow(v), k, "before-$it ") }
                c.createStatement().use { it.executeUpdate("DELETE FROM $schema.e_$v") }; c.commit()
                val after = (0 until 2).map { i -> try { save(c, multirow(v), k, "after-$i "); "ok" } catch (e: java.sql.SQLException) { c.rollback(); "FAILED ${e.sqlState}" } }
                println("PROBE seed=$v re-create over orphans: $after, history ${rows("SELECT version, split_part(data->>'label', ' ', 1) FROM $schema.h_$v ORDER BY version")}")
                c.createStatement().use { it.execute("TRUNCATE $schema.e_$v, $schema.h_$v") }; c.commit()
            }
            // Half the chunks insert, half update the same keys.
            val ms = mapOf("one" to mutableListOf<Double>(), "clock" to mutableListOf())
            repeat(8) { r -> (if (r % 2 == 0) listOf("one", "clock") else listOf("clock", "one")).forEach { v ->
                val chunks = List(5) { List(1001) { bytes() to bytes() } }
                val t = System.nanoTime()
                chunks.forEach { save(c, multirow(v), it, "i") }; chunks.forEach { save(c, multirow(v), it, "u") }
                val d = (System.nanoTime() - t) / 1e6
                if (r > 0) ms.getValue(v) += d
                c.createStatement().use { it.execute("TRUNCATE $schema.e_$v, $schema.h_$v") }; c.commit()
            } }
            ms.forEach { (v, all) -> all.sorted().let { println("PROBE cost seed=%-5s 10,010 saves median %.0f ms, range %.0f..%.0f".format(v, it[3], it.first(), it.last())) } }
        } }
        ddl("DROP SCHEMA IF EXISTS $schema CASCADE")
    }
}
