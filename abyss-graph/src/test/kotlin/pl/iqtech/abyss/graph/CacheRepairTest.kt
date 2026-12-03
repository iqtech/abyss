package pl.iqtech.abyss.graph

import com.hazelcast.map.MapInterceptor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

// Issue commit-cache-divergence-and-pool-sizing, phase #2. A cache write that fails after the store commit
// must not leave the cache serving something the store no longer says: the failed op's keys are evicted and
// its adjacency owners dropped, so reads fall back to the store. Cache-only mode has nothing to fall back
// to, so there the failure is a Left.

// Fails exactly one matching write, then lets everything through (so the repair's own writes succeed).
// Interceptors see values, not keys, hence the value predicates. Entry processors go through them too
// (phase #2 spike).
private class FailOnce(
    private val onPut: (old: Any?, new: Any?) -> Boolean = { _, _ -> false },
    private val onRemove: (removed: Any?) -> Boolean = { false },
) : MapInterceptor {
    val fired = AtomicBoolean(false)
    private fun boom(match: Boolean) { if (match && fired.compareAndSet(false, true)) throw IllegalStateException("injected cache failure") }
    override fun interceptGet(value: Any?): Any? = null
    override fun afterGet(value: Any?) {}
    override fun interceptPut(oldValue: Any?, newValue: Any?): Any? { boom(onPut(oldValue, newValue)); return null }
    override fun afterPut(value: Any?) {}
    override fun interceptRemove(removedValue: Any?): Any? { boom(onRemove(removedValue)); return null }
    override fun afterRemove(value: Any?) {}
}

private fun Any?.named(name: String) = this is TestNode && this.name == name
private fun Any?.hasNeighbor(nid: NodeId) = this is AdjacencyValue && entries.any { it.neighborId == nid }

class CacheRepairTest {
    private val names = mutableListOf<String>()
    private val interceptors = mutableListOf<Pair<String, String>>()
    private val store = BlockingCommitStore()

    // Five nodes, edges a>b and a>d: odd count, asymmetric out-degree (a=2, others 0).
    private val n = listOf("a", "b", "c", "d", "e").map { TestNode(id = Uuid.random(), name = it) }
    private val a = n[0]; private val b = n[1]; private val c = n[2]; private val d = n[3]; private val e = n[4]
    private fun nid(x: TestNode) = huid.toNodeId(x.id)
    private fun edge(from: TestNode, to: TestNode) = TestEdge(fromId = from.id, toId = to.id, label = "${from.name}-${to.name}")

    private fun graph(prefix: String, persistent: Boolean = true, async: Boolean = false): AbyssGraphSchema<Uuid> {
        names += listOf("$prefix-nodes", "$prefix-edges", "$prefix-edges-adjacency", "$prefix-edges-ephemeral")
        return AbyssGraphSchema(UuidKeyAdapter, graphTestHz, "$prefix-nodes", "$prefix-edges",
            persistentStore = if (persistent) store else null, asyncCachePopulation = async, module = graphTestModule)
    }
    private fun intercept(map: String, i: FailOnce): FailOnce { interceptors += map to graphTestHz.getMap<Any, Any>(map).addInterceptor(i); return i }
    private suspend fun AbyssGraphSchema<Uuid>.outLabels(x: TestNode) = outEdges(x.id).toList().map { (it as TestEdge).label }.toSet()
    private suspend fun AbyssGraphSchema<Uuid>.name(x: TestNode) = (node(x.id).getOrNull() as TestNode?)?.name

    private val g = graph("crt")

    @BeforeTest
    fun setup() = runBlocking {
        g.transaction {
            n.forEach { addNode(it) }
            addEdge(edge(a, b)); addEdge(edge(a, d))
        }.getOrNull() ?: error("setup failed")
        assertEquals(setOf("a-b", "a-d"), g.outLabels(a), "a's out side loaded before the failing write")
    }

    @AfterTest
    fun cleanup() {
        interceptors.forEach { (map, id) -> graphTestHz.getMap<Any, Any>(map).removeInterceptor(id) }
        names.forEach { graphTestHz.getMap<Any, Any>(it).clear() }
    }

    @Test
    fun `R1 failed node put - read serves the committed value, not the stale one`() = runBlocking {
        val fault = intercept("crt-nodes", FailOnce(onPut = { _, new -> new.named("b2") }))
        val r = g.transaction { modifyNode(b.id) { (it as TestNode).copy(name = "b2") } }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertTrue(r.isRight(), "the store committed, so the transaction succeeded: $r")
        assertEquals("b2", (store.nodes[nid(b)] as TestNode).name, "commit landed in the store")
        assertEquals("b2", g.name(b), "read must not serve the stale value")
    }

    @Test
    fun `R2 failed node remove - deleted node is not served from cache`() = runBlocking {
        val fault = intercept("crt-nodes", FailOnce(onRemove = { it.named("e") }))
        val r = g.transaction { removeNode(e.id) }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertTrue(r.isRight(), "the store committed, so the transaction succeeded: $r")
        assertNull(store.nodes[nid(e)], "delete landed in the store")
        assertNull(g.name(e), "deleted node must not be served from cache")
    }

    @Test
    fun `R3 failed index add - committed edge appears on the loaded side`() = runBlocking {
        val fault = intercept("crt-edges-adjacency", FailOnce(onPut = { old, new -> new.hasNeighbor(nid(c)) && !old.hasNeighbor(nid(c)) }))
        val r = g.transaction { addEdge(edge(a, c)) }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertTrue(r.isRight(), "the store committed, so the transaction succeeded: $r")
        assertTrue(store.edges.any { it.fromId == nid(a) && it.toId == nid(c) }, "commit landed in the store")
        assertEquals(setOf("a-b", "a-c", "a-d"), g.outLabels(a), "loaded side must include the committed edge")
    }

    @Test
    fun `R4 failed index remove - removed edge is gone from the loaded side`() = runBlocking {
        val fault = intercept("crt-edges-adjacency", FailOnce(
            onPut = { old, new -> old.hasNeighbor(nid(d)) && !new.hasNeighbor(nid(d)) },
            onRemove = { it.hasNeighbor(nid(d)) },
        ))
        val r = g.transaction { removeEdge(a.id, d.id, "test_edge") }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertTrue(r.isRight(), "the store committed, so the transaction succeeded: $r")
        assertTrue(store.edges.none { it.fromId == nid(a) && it.toId == nid(d) }, "delete landed in the store")
        assertEquals(setOf("a-b"), g.outLabels(a), "loaded side must not list the removed edge")
        // Key-only read straight off the index, the path cascade deletes use (no value heal behind it).
        assertEquals(setOf(nid(b)), g.traversalEngine.outAt(nid(a), null, needValue = false, includeEphemeral = false).toList().map { it.toId }.toSet(),
            "index must not keep the removed neighbor")
    }

    @Test
    fun `R5 async population - failed node put is repaired off the callback`() = runBlocking {
        val ga = graph("crt-async", async = true)
        ga.transaction { addNode(b) }.getOrNull() ?: error("setup failed")
        withTimeoutOrNull(5_000) { while (ga.name(b) != "b") delay(20) } ?: error("async setup never landed")
        val fault = intercept("crt-async-nodes", FailOnce(onPut = { _, new -> new.named("b2") }))
        val r = ga.transaction { modifyNode(b.id) { (it as TestNode).copy(name = "b2") } }
        assertTrue(r.isRight(), "$r")
        val seen = withTimeoutOrNull(5_000) { while (ga.name(b) != "b2") delay(20); "b2" }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertEquals("b2", seen, "async repair must make the read reach the committed value")
    }

    @Test
    fun `R6 cache-only mode - failed write is a Left, nothing to repair from`() = runBlocking<Unit> {
        val gc = graph("crt-co", persistent = false)
        val x = TestNode(id = Uuid.random(), name = "x")
        val fault = intercept("crt-co-nodes", FailOnce(onPut = { _, new -> new.named("x") }))
        val r = gc.transaction { addNode(x) }
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertIs<AbyssError.Unexpected>(r.leftOrNull(), "cache-only: the cache write is the commit, its failure must be reported: $r")
    }
}
