package pl.iqtech.abyss.graph

import arrow.core.Either
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import pl.iqtech.abyss.store.api.AbyssEphemeralStoreLike
import pl.iqtech.abyss.store.api.AbyssEphemeralStoreTransactionLike
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreLike
import pl.iqtech.abyss.store.api.AbyssStoreTransactionLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.StoredEdge
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// Issue commit-cache-divergence-and-pool-sizing, phase #1. A store commit runs blocking JDBC inside
// withContext(Dispatchers.IO): cancellation can't interrupt it, so it lands, and withContext then drops the
// result for a cancelled caller. Without the fix the cache update is skipped and the cache diverges from the store.

// Arms a latch so that exactly one commit blocks mid-flight; setup commits pass straight through.
private class CommitGate {
    @Volatile var armed = false
    val started = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    fun pass() { if (armed) { started.complete(Unit); release.await() } }
}

// Same shape as YugabytePersistentStore.transaction: Either.catch { withContext(IO) { blocking commit } }.
// The default batchTransaction delegates here, so this also covers the batch path.
private class BlockingCommitStore : AbyssStoreLike {
    val gate = CommitGate()
    val nodes = ConcurrentHashMap<NodeId, NodeLike<*>>()
    val edges = CopyOnWriteArrayList<StoredEdge>()
    override suspend fun loadNode(id: NodeId): Either<AbyssError, Pair<NodeLike<*>?, Duration?>> = Either.Right(nodes[id] to null)
    override suspend fun loadNodes(ids: Collection<NodeId>): Either<AbyssError, Map<NodeId, Pair<NodeLike<*>?, Duration?>>> =
        Either.Right(ids.mapNotNull { id -> nodes[id]?.let { id to (it to null) } }.toMap())
    override suspend fun loadEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Pair<EdgeLike<*, *>?, Duration?>> =
        Either.Right(edges.find { it.fromId == fromId && it.toId == toId }?.let { it.edge to null } ?: (null to null))
    override suspend fun loadEdges(fromId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(edges.filter { it.fromId == fromId })
    override suspend fun loadInEdges(toId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(edges.filter { it.toId == toId })
    override suspend fun transaction(block: suspend AbyssStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
        Either.catch {
            val pending = mutableListOf<() -> Unit>()
            block(object : AbyssStoreTransactionLike {
                override fun saveNode(id: NodeId, node: NodeLike<*>, tags: Set<String>) { pending += { nodes[id] = node } }
                override fun saveEdge(fromId: NodeId, toId: NodeId, edge: EdgeLike<*, *>, tags: Set<String>) {
                    pending += { edges.removeIf { it.fromId == fromId && it.toId == toId }; edges += StoredEdge(fromId, toId, edge, null, "test_node") }
                }
                override fun deleteNode(id: NodeId) { pending += { nodes.remove(id) } }
                override fun deleteEdge(fromId: NodeId, toId: NodeId, type: String) { pending += { edges.removeIf { it.fromId == fromId && it.toId == toId } } }
            })
            withContext(Dispatchers.IO) {
                gate.pass()
                pending.forEach { it() } // the commit lands
            }
        }.mapLeft { AbyssError.Unexpected(it) }
}

// Same shape as YugabyteEphemeralStore / HazelcastEphemeralStore.transaction.
private class BlockingCommitEphemeralStore : AbyssEphemeralStoreLike {
    val gate = CommitGate()
    val nodes = ConcurrentHashMap<NodeId, NodeLike<*>>()
    override suspend fun loadNode(id: NodeId): Either<AbyssError, Pair<NodeLike<*>?, Duration?>> = Either.Right(nodes[id] to null)
    override suspend fun loadEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Pair<EdgeLike<*, *>?, Duration?>> = Either.Right(null to null)
    override suspend fun loadEdges(fromId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(emptyList())
    override suspend fun transaction(block: suspend AbyssEphemeralStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
        Either.catch {
            val pending = mutableListOf<() -> Unit>()
            block(object : AbyssEphemeralStoreTransactionLike {
                override fun saveNode(id: NodeId, node: NodeLike<*>, ttl: Duration, tags: Set<String>) { pending += { nodes[id] = node } }
                override fun saveEdge(fromId: NodeId, toId: NodeId, edge: EdgeLike<*, *>, ttl: Duration, tags: Set<String>) {}
                override fun deleteNode(id: NodeId) { pending += { nodes.remove(id) } }
                override fun deleteEdge(fromId: NodeId, toId: NodeId, type: String) {}
            })
            withContext(Dispatchers.IO) {
                gate.pass()
                pending.forEach { it() }
            }
        }.mapLeft { AbyssError.Unexpected(it) }
}

class CancelDuringCommitTest {
    private val maps = listOf("cdc-nodes", "cdc-edges", "cdc-edges-adjacency")
    private val store = BlockingCommitStore()
    private val eph = BlockingCommitEphemeralStore()
    private val g = AbyssGraphSchema(UuidKeyAdapter, graphTestHz, "cdc-nodes", "cdc-edges",
        persistentStore = store, ephemeralStore = eph, module = graphTestModule)
    private val nodesMap = graphTestHz.getMap<NodeId, Any>("cdc-nodes")

    // Five nodes, edges a>b and a>d: odd count, asymmetric out-degree (a=2, others 0).
    private val n = listOf("a", "b", "c", "d", "e").map { TestNode(id = Uuid.random(), name = it) }
    private val a = n[0]; private val b = n[1]; private val c = n[2]; private val d = n[3]; private val e = n[4]
    private fun nid(x: TestNode) = huid.toNodeId(x.id)
    private fun edge(from: TestNode, to: TestNode) = TestEdge(fromId = from.id, toId = to.id, label = "${from.name}-${to.name}")
    private suspend fun outLabels(x: TestNode) = g.outEdges(x.id).toList().map { (it as TestEdge).label }.toSet()

    @BeforeTest
    fun setup() = runBlocking {
        g.transaction {
            n.forEach { addNode(it) }
            addEdge(edge(a, b)); addEdge(edge(a, d))
        }.getOrNull() ?: error("setup failed")
        assertEquals(setOf("a-b", "a-d"), outLabels(a), "a's out side populated before the cancelled transaction")
    }

    @AfterTest
    fun cleanup() = maps.forEach { graphTestHz.getMap<Any, Any>(it).clear() }

    // Launches tx, cancels the caller while the commit is blocked, then lets the commit land.
    private fun cancelMidCommit(gate: CommitGate, tx: suspend CoroutineScope.() -> Unit) = runBlocking {
        gate.armed = true
        val job = launch(Dispatchers.Default) { tx() }
        gate.started.await()
        job.cancel()
        gate.release.countDown()
        job.join()
        assertTrue(job.isCancelled, "caller must still observe its cancellation")
    }

    @Test
    fun `P1a transaction - cancelled modifyNode leaves no stale value cached`() {
        cancelMidCommit(store.gate) { g.transaction { modifyNode(b.id) { (it as TestNode).copy(name = "b2") } } }
        assertEquals("b2", (store.nodes[nid(b)] as TestNode).name, "commit landed in the store")
        runBlocking { assertEquals("b2", (g.node(b.id).getOrNull() as TestNode?)?.name, "read must not serve the stale value") }
    }

    @Test
    fun `P1b transaction - cancelled addEdge appears on an already populated side`() {
        cancelMidCommit(store.gate) { g.transaction { addEdge(edge(a, c)) } }
        assertTrue(store.edges.any { it.fromId == nid(a) && it.toId == nid(c) }, "commit landed in the store")
        runBlocking { assertEquals(setOf("a-b", "a-c", "a-d"), outLabels(a), "populated index side must include the committed edge") }
    }

    @Test
    fun `P1c transaction - cancelled removeNode does not resurrect from cache`() {
        cancelMidCommit(store.gate) { g.transaction { removeNode(e.id) } }
        assertNull(store.nodes[nid(e)], "delete landed in the store")
        runBlocking { assertNull(g.node(e.id).getOrNull(), "deleted node must not be served from cache") }
    }

    @Test
    fun `P2 batchTransaction - cancelled addEdge appears on an already populated side`() {
        cancelMidCommit(store.gate) { g.batchTransaction(batchSize = 2) { addEdge(edge(a, c)) } }
        assertTrue(store.edges.any { it.fromId == nid(a) && it.toId == nid(c) }, "commit landed in the store")
        runBlocking { assertEquals(setOf("a-b", "a-c", "a-d"), outLabels(a), "populated index side must include the committed edge") }
    }

    // Asserts nodesMap directly: an ephemeral miss falls back to the ephemeral store, so a read would hide the gap.
    @Test
    fun `P3 ephemeral - cancelled addNode reaches the cache`() {
        val x = TestNode(id = Uuid.random(), name = "x")
        cancelMidCommit(eph.gate) { g.ephemeral(ttl = 60.seconds) { addNode(x) } }
        assertEquals(x, eph.nodes[nid(x)], "commit landed in the ephemeral store")
        assertEquals(x, nodesMap[nid(x)], "cache must match the store after a committed write")
    }

    // Guards the fix itself: NonCancellable disables the store's own entry check, so without ensureActive()
    // a caller cancelled before the commit would still commit. The tx cancels its own caller after addNode(x);
    // an edgeless addNode does no preCommit reads, so nothing suspends before the worker's check.
    private fun assertCancelledBeforeCommitWritesNothing(
        storeNodes: Map<NodeId, NodeLike<*>>,
        tx: suspend (TestNode, suspend () -> Unit) -> Unit
    ) = runBlocking {
        val x = TestNode(id = Uuid.random(), name = "x")
        val job = launch(Dispatchers.Default) { tx(x) { currentCoroutineContext().job.cancel() } }
        job.join()
        assertTrue(job.isCancelled)
        assertNull(storeNodes[nid(x)], "a caller cancelled before the commit must not commit")
        assertFalse(nodesMap.containsKey(nid(x)), "nor touch the cache")
    }

    @Test
    fun `P4a transaction - caller cancelled before the commit writes nothing`() =
        assertCancelledBeforeCommitWritesNothing(store.nodes) { x, cancel -> g.transaction { addNode(x); cancel() } }

    @Test
    fun `P4b batchTransaction - caller cancelled before the commit writes nothing`() =
        assertCancelledBeforeCommitWritesNothing(store.nodes) { x, cancel -> g.batchTransaction(batchSize = 2) { addNode(x); cancel() } }

    @Test
    fun `P4c ephemeral - caller cancelled before the commit writes nothing`() =
        assertCancelledBeforeCommitWritesNothing(eph.nodes) { x, cancel -> g.ephemeral(ttl = 60.seconds) { addNode(x); cancel() } }
}
