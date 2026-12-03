package pl.iqtech.abyss.graph

import arrow.core.Either
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import pl.iqtech.abyss.store.api.AbyssEphemeralStoreLike
import pl.iqtech.abyss.store.api.AbyssEphemeralStoreTransactionLike
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreTransactionLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.StoredEdge
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// Issue commit-cache-divergence-and-pool-sizing, phase #4 (D3): the write-path AbyssMetrics events (TODO 2.35
// subset) fire once per commit with real counts, in both cache population modes, and a throwing listener never
// costs a commit or its cache population.

private sealed interface Ev {
    data class Commit(val kind: CommitKind, val ops: Int, val failed: Boolean, val storeNanos: Long) : Ev
    data class Population(val ops: Int, val failedOps: Int, val nanos: Long) : Ev
    data class Repair(val ops: Int, val unrepairable: Int, val failed: Boolean, val nanos: Long) : Ev
    data class Fanout(val kind: CommitKind) : Ev
    data class Partial(val committed: Int, val total: Int) : Ev
}

private class Recording : AbyssMetrics {
    val events: MutableList<Ev> = Collections.synchronizedList(mutableListOf())
    override fun commit(kind: CommitKind, ops: Int, failed: Boolean, storeNanos: Long) { events += Ev.Commit(kind, ops, failed, storeNanos) }
    override fun cachePopulation(ops: Int, failedOps: Int, nanos: Long) { events += Ev.Population(ops, failedOps, nanos) }
    override fun cacheRepair(ops: Int, unrepairable: Int, failed: Boolean, nanos: Long) { events += Ev.Repair(ops, unrepairable, failed, nanos) }
    override fun deleteFanoutFailed(kind: CommitKind) { events += Ev.Fanout(kind) }
    override fun batchPartiallyCommitted(committed: Int, total: Int) { events += Ev.Partial(committed, total) }
    inline fun <reified E : Ev> of() = events.toList().filterIsInstance<E>()
}

// A batch commit that lands the first `commitFirst` ops, then fails (what YugabytePersistentStore reports for a
// chunk failing partway).
private class PartialBatchStore(private val commitFirst: Int) : pl.iqtech.abyss.store.api.AbyssStoreLike by BlockingCommitStore() {
    override suspend fun batchTransaction(batchSize: Int, block: suspend AbyssStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
        Either.Left(AbyssError.BatchPartiallyCommitted(commitFirst, RuntimeException("chunk failed")))
}

// Ephemeral side whose commits (and so the persistent transaction's delete fanout) always fail.
private class FailingEphemeralStore : AbyssEphemeralStoreLike {
    override suspend fun loadNode(id: NodeId): Either<AbyssError, Pair<NodeLike<*>?, Duration?>> = Either.Right(null to null)
    override suspend fun loadEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Pair<EdgeLike<*, *>?, Duration?>> = Either.Right(null to null)
    override suspend fun loadEdges(fromId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(emptyList())
    override suspend fun transaction(block: suspend AbyssEphemeralStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
        Either.Left(AbyssError.Unexpected(RuntimeException("ephemeral down")))
}

class WriteMetricsTest {
    private val names = mutableListOf<String>()
    private val interceptors = mutableListOf<Pair<String, String>>()

    private fun graph(prefix: String, m: AbyssMetrics, store: pl.iqtech.abyss.store.api.AbyssStoreLike = BlockingCommitStore(),
                      eph: AbyssEphemeralStoreLike? = BlockingCommitEphemeralStore(), async: Boolean = false): AbyssGraphSchema<Uuid> {
        names += listOf("$prefix-nodes", "$prefix-edges", "$prefix-edges-adjacency")
        return AbyssGraphSchema(UuidKeyAdapter, graphTestHz, "$prefix-nodes", "$prefix-edges", persistentStore = store,
            ephemeralStore = eph, asyncCachePopulation = async, module = graphTestModule, metrics = m)
    }

    @AfterTest
    fun cleanup() {
        interceptors.forEach { (map, id) -> graphTestHz.getMap<Any, Any>(map).removeInterceptor(id) }
        names.forEach { graphTestHz.getMap<Any, Any>(it).clear() }
    }

    // Three ops, asymmetric: two nodes and one edge between them.
    private val x = TestNode(id = Uuid.random(), name = "x")
    private val y = TestNode(id = Uuid.random(), name = "y")
    private val xy = TestEdge(fromId = x.id, toId = y.id, label = "x-y")

    @Test
    fun `W1 transaction reports one commit and one cache population with real counts`() = runBlocking {
        val m = Recording()
        val r = graph("wm1", m).transaction { addNode(x); addNode(y); addEdge(xy) }
        assertTrue(r.isRight(), "$r")
        assertEquals(1 to 1, m.of<Ev.Commit>().size to m.of<Ev.Population>().size, "one commit and one cache population event")
        val c = m.of<Ev.Commit>().single()
        assertEquals(Ev.Commit(CommitKind.TRANSACTION, 3, false, c.storeNanos), c); assertTrue(c.storeNanos > 0)
        val p = m.of<Ev.Population>().single()
        assertEquals(Ev.Population(3, 0, p.nanos), p); assertTrue(p.nanos > 0)
        assertEquals(emptyList(), m.of<Ev.Repair>())
    }

    @Test
    fun `W2 batchTransaction and ephemeral report their own kind`() = runBlocking {
        val m = Recording()
        val g = graph("wm2", m)
        g.batchTransaction(batchSize = 2) { addNode(x); addNode(y); addEdge(xy) }.getOrNull() ?: error("batch failed")
        val z = TestNode(id = Uuid.random(), name = "z")
        g.ephemeral(ttl = 60.seconds) { addNode(z) }.getOrNull() ?: error("ephemeral failed")
        assertEquals(listOf(CommitKind.BATCH to 3, CommitKind.EPHEMERAL to 1), m.of<Ev.Commit>().map { it.kind to it.ops })
        assertEquals(listOf(3 to 0, 1 to 0), m.of<Ev.Population>().map { it.ops to it.failedOps })
    }

    @Test
    fun `W3 a failed cache write is counted and its repair reported`() = runBlocking {
        val m = Recording()
        val g = graph("wm3", m)
        val fault = FailOnce(onPut = { _, new -> new.named("y") })
        interceptors += "wm3-nodes" to graphTestHz.getMap<Any, Any>("wm3-nodes").addInterceptor(fault)
        g.transaction { addNode(x); addNode(y); addEdge(xy) }.getOrNull() ?: error("transaction failed")
        assertTrue(fault.fired.get(), "fault must have been injected")
        assertEquals(listOf(3 to 1), m.of<Ev.Population>().map { it.ops to it.failedOps })
        assertEquals(listOf(Triple(1, 0, false)), m.of<Ev.Repair>().map { Triple(it.ops, it.unrepairable, it.failed) })
    }

    @Test
    fun `W4 async population reports once, after every write settled`() = runBlocking {
        val m = Recording()
        val g = graph("wm4", m, async = true)
        val fault = FailOnce(onPut = { _, new -> new.named("y") })
        interceptors += "wm4-nodes" to graphTestHz.getMap<Any, Any>("wm4-nodes").addInterceptor(fault)
        g.transaction { addNode(x); addNode(y); addEdge(xy) }.getOrNull() ?: error("transaction failed")
        withTimeoutOrNull(5_000) { while (m.of<Ev.Repair>().isEmpty()) delay(20) } ?: error("async repair event never fired")
        delay(200) // a duplicate would show up here
        assertEquals(listOf(3 to 1), m.of<Ev.Population>().map { it.ops to it.failedOps })
        assertEquals(1, m.of<Ev.Repair>().size)
    }

    @Test
    fun `W5 a partially committed batch reports committed and total`() = runBlocking {
        val m = Recording()
        val ns = List(5) { TestNode(id = Uuid.random(), name = "n$it") }
        val r = graph("wm5", m, store = PartialBatchStore(commitFirst = 2)).batchTransaction(batchSize = 2) { ns.forEach { addNode(it) } }
        assertTrue(r.isLeft(), "$r")
        assertEquals(listOf(Ev.Partial(2, 5)), m.of<Ev.Partial>())
        assertEquals(listOf(Triple(CommitKind.BATCH, 5, true)), m.of<Ev.Commit>().map { Triple(it.kind, it.ops, it.failed) })
    }

    @Test
    fun `W6 a failed delete fanout is reported, the commit still succeeds`() = runBlocking {
        val m = Recording()
        val g = graph("wm6", m, eph = FailingEphemeralStore())
        g.transaction { addNode(x) }.getOrNull() ?: error("setup failed")
        val r = g.transaction { removeNode(x.id) }
        assertTrue(r.isRight(), "$r")
        assertEquals(listOf(Ev.Fanout(CommitKind.TRANSACTION)), m.of<Ev.Fanout>())
    }

    @Test
    fun `W6b a failed delete fanout in a batch reports BATCH`() = runBlocking {
        val m = Recording()
        val g = graph("wm6b", m, eph = FailingEphemeralStore())
        g.transaction { addNode(x) }.getOrNull() ?: error("setup failed")
        val r = g.batchTransaction(batchSize = 2) { removeNode(x.id) }
        assertTrue(r.isRight(), "$r")
        assertEquals(listOf(Ev.Fanout(CommitKind.BATCH)), m.of<Ev.Fanout>())
    }

    // Persistent side whose commits fail, so the ephemeral commit's delete fanout to it fails.
    private class FailingCommitStore : pl.iqtech.abyss.store.api.AbyssStoreLike by BlockingCommitStore() {
        override suspend fun transaction(block: suspend AbyssStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> =
            Either.Left(AbyssError.Unexpected(RuntimeException("persistent down")))
    }

    @Test
    fun `W6c a failed persistent delete fanout from an ephemeral commit reports EPHEMERAL`() = runBlocking {
        val m = Recording()
        val g = graph("wm6c", m, store = FailingCommitStore())
        val r = g.ephemeral(ttl = 60.seconds) { addNode(x); removeNode(y.id) }
        assertTrue(r.isRight(), "$r")
        assertEquals(listOf(Ev.Fanout(CommitKind.EPHEMERAL)), m.of<Ev.Fanout>())
    }

    @Test
    fun `W7 a throwing listener costs neither the commit nor the cache`() = runBlocking {
        val g = graph("wm7", object : AbyssMetrics {
            override fun commit(kind: CommitKind, ops: Int, failed: Boolean, storeNanos: Long) = throw IllegalStateException("listener boom")
            override fun cachePopulation(ops: Int, failedOps: Int, nanos: Long) = throw IllegalStateException("listener boom")
        })
        val r = g.transaction { addNode(x) }
        assertTrue(r.isRight(), "$r")
        assertEquals(x, graphTestHz.getMap<NodeId, Any>("wm7-nodes")[huid.toNodeId(x.id)], "cache populated despite the listener")
    }
}
