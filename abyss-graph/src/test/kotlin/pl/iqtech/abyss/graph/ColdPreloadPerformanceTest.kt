package pl.iqtech.abyss.graph

import arrow.core.Either
import arrow.core.right
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreLike
import pl.iqtech.abyss.store.api.AbyssStoreTransactionLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.StoredEdge
import pl.iqtech.abyss.store.api.UuidKeyAdapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.measureTime
import kotlin.uuid.Uuid

// Perf suite (-Pperf) for TODO 1.39: cold warm of a supernode shaped like ops' alarms:active anchor (107k
// out-edges), through the worker, store answering instantly. Public API only, so the same file runs against
// pre-fix commits for a before/after (see docs/performance.md). -Dedges=N overrides the degree.
class ColdPreloadPerformanceTest {
    private class InstantStore(private val out: List<StoredEdge>) : AbyssStoreLike {
        override suspend fun loadNode(id: NodeId): Either<AbyssError, Pair<NodeLike<*>?, Duration?>> = Either.Right(null to null)
        override suspend fun loadEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Pair<EdgeLike<*, *>?, Duration?>> = Either.Right(null to null)
        override suspend fun loadEdges(fromId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(out)
        override suspend fun loadInEdges(toId: NodeId): Either<AbyssError, List<StoredEdge>> = Either.Right(emptyList())
        override suspend fun transaction(block: suspend AbyssStoreTransactionLike.() -> Unit): Either<AbyssError, Unit> = Unit.right()
    }

    @Test fun `cold warm of a 107k-edge supernode`() {
        if (System.getProperty("perf") == null) return
        val n = Integer.getInteger("edges", 107_000)
        val hub = Uuid.random()
        val out = (0 until n).map { i ->
            val to = Uuid.random()
            StoredEdge(huid.toNodeId(hub), huid.toNodeId(to), TestEdge(fromId = hub, toId = to, label = "e$i"), null, "test_node")
        }
        val g = AbyssGraphSchema(UuidKeyAdapter, graphTestHz, "cold-preload-nodes", "cold-preload-edges", persistentStore = InstantStore(out), module = graphTestModule)
        var got = 0
        val ms = measureTime { got = runBlocking { g.outEdges(hub).toList() }.size }.inWholeMilliseconds
        println("\ncold warm, $n out-edges: ${ms}ms")
        listOf("cold-preload-nodes", "cold-preload-edges", "cold-preload-edges-adjacency").forEach { graphTestHz.getMap<Any, Any>(it).clear() }
        assertEquals(n, got, "every edge comes back from the cold warm")
    }
}
