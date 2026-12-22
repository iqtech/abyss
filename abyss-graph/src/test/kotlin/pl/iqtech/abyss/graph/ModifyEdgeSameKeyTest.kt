package pl.iqtech.abyss.graph

import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import pl.iqtech.abyss.dsl.outEdges
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// flow modifyedge-same-key-delete-insert: modifyEdge staged RemoveEdge + AddEdge even when the transform kept
// (from, to, type). These cover the cache and the other layer; round trips and tags need the real store, see
// ModifyEdgeSameKeyStoreTest in abyss-store-yugabyte.
class ModifyEdgeSameKeyTest {
    private val maps = listOf("mesk-nodes", "mesk-edges", "mesk-edges-adjacency")
    private val store = BlockingCommitStore()
    private fun graph(hz: HazelcastInstance) = AbyssGraphSchema(UuidKeyAdapter, hz, "mesk-nodes", "mesk-edges",
        persistentStore = store, ephemeralStore = BlockingCommitEphemeralStore(), module = graphTestModule)
    private val g = graph(graphTestHz)

    // Out-degrees a=3, b=1, others 0.
    private val n = listOf("a", "b", "c", "d", "e").map { TestNode(id = Uuid.random(), name = it) }
    private val a = n[0]; private val b = n[1]; private val c = n[2]; private val d = n[3]; private val e = n[4]
    private fun edge(from: TestNode, to: TestNode) = TestEdge(fromId = from.id, toId = to.id, label = "${from.name}-${to.name}")
    private fun name(id: Any?) = n.single { it.id == id }.name
    private suspend fun AbyssGraphSchema<Uuid>.targets(x: TestNode) = outEdges(x.id).toList().map { name(it.toId) }.sorted()
    private fun storedTargets(x: TestNode) = store.edges.filter { it.fromId == huid.toNodeId(x.id) }.map { name(it.edge.toId) }.sorted()

    @BeforeTest fun setup() = runBlocking {
        g.transaction {
            n.forEach { addNode(it) }
            addEdge(edge(a, b)); addEdge(edge(a, c)); addEdge(edge(a, d)); addEdge(edge(b, c))
        }.getOrNull() ?: error("setup failed")
        assertEquals(listOf("b", "c", "d"), g.targets(a), "a's out side is loaded before the modify")
    }

    @AfterTest fun cleanup() = maps.forEach { graphTestHz.getMap<Any, Any>(it).clear() }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T : Any> proxy(target: T, crossinline before: (Method) -> Unit = {}, crossinline after: (Method, Array<Any?>?, Any?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args ->
            before(m)
            val r = try { m.invoke(target, *(args ?: emptyArray())) } catch (ex: InvocationTargetException) { throw ex.targetException }
            after(m, args, r)
        } as T

    // Runs [read] right before each adjacency mutation the writer submits, i.e. in every gap a concurrent
    // reader can land in. The reader is a second schema over the same maps, as another pod would be. One
    // caller's operations on a partition run in order, so its read sees every mutation submitted before it.
    private fun readingBetweenMutations(read: suspend () -> Unit): HazelcastInstance = proxy(graphTestHz) { m, args, r ->
        if (m.name != "getMap" || args!![0] != "mesk-edges-adjacency") r
        else proxy(r as IMap<*, *>, before = { if (it.name == "submitToKey") runBlocking { read() } }) { _, _, res -> res }
    }

    // ── red on delete + insert ──────────────────────────────────────────────────────────────────────

    @Test fun `1 a concurrent reader never loses the edge while its value is modified`() = runBlocking<Unit> {
        val seen = mutableListOf<List<String>>()
        val writer = graph(readingBetweenMutations { seen += g.targets(a) })

        val result = writer.transaction { modifyEdge(a.id, c.id, "test_edge") { (it as TestEdge).copy(label = "changed") } }

        assertTrue(result.isRight(), "$result")
        assertTrue(seen.isNotEmpty(), "the reader never ran")
        assertEquals(setOf(listOf("b", "c", "d")), seen.toSet(), "a's targets as read between the writer's cache mutations: $seen")
        assertEquals("changed", g.outEdges(a.id).toList().map { it as TestEdge }.single { it.toId == c.id }.label)
    }

    // The delete half fans out to the persistent store, and the TTL copy that replaces the edge expires.
    @Test fun `2 an ephemeral modify keeps the persistent edge`() = runBlocking<Unit> {
        val result = g.ephemeral(ttl = 60.seconds) { modifyEdge(a.id, c.id, "test_edge") { (it as TestEdge).copy(label = "ttl") } }

        assertTrue(result.isRight(), "$result")
        assertEquals(listOf("b", "c", "d"), storedTargets(a), "persistent store")
        assertEquals(listOf("b", "c", "d"), g.targets(a), "traversal")
    }

    // ── green before and after: a moved key still removes the old edge ──────────────────────────────

    // readEdge doesn't see the staged add, so the transform gets null. Skipping the remove on null would
    // commit both edges.
    @Test fun `3 an edge added and retargeted in one transaction ends up only at the new target`() = runBlocking<Unit> {
        var old: EdgeLike<Uuid, Uuid>? = edge(b, e)
        val result = g.transaction {
            addEdge(edge(b, e))
            modifyEdge(b.id, e.id, "test_edge") { old = it; edge(b, d) }
        }

        assertTrue(result.isRight(), "$result")
        assertEquals(null, old, "the staged add is not visible to the transform")
        assertEquals(listOf("c", "d"), storedTargets(b), "persistent store")
        assertEquals(listOf("c", "d"), g.targets(b), "traversal")
    }

    // Same endpoints, another class: the type is part of the key, so this is a move.
    @Test fun `4 a transform returning another edge class replaces the old edge`() = runBlocking<Unit> {
        val result = g.transaction { modifyEdge(a.id, c.id, "test_edge") { TypedEdge(fromId = a.id, toId = c.id) } }

        assertTrue(result.isRight(), "$result")
        assertEquals(listOf("TypedEdge"), g.outEdges(a.id).toList().filter { it.toId == c.id }.map { it::class.simpleName })
        assertEquals(listOf("b", "c", "d"), g.targets(a))
    }
}
