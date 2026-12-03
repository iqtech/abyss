package pl.iqtech.abyss.graph

import arrow.core.Either
import com.hazelcast.map.MapInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

// In-memory stores shaped like the real ones: Either.catch { withContext(IO) { commit } }. The CommitGate
// stays unarmed unless a test arms it (CancelDuringCommitTest), so by default commits pass straight through.

// Arms a latch so that exactly one commit blocks mid-flight; setup commits pass straight through.
internal class CommitGate {
    @Volatile var armed = false
    val started = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    fun pass() { if (armed) { started.complete(Unit); release.await() } }
}

// Same shape as YugabytePersistentStore.transaction: Either.catch { withContext(IO) { blocking commit } }.
// The default batchTransaction delegates here, so this also covers the batch path.
internal class BlockingCommitStore : AbyssStoreLike {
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
internal class BlockingCommitEphemeralStore : AbyssEphemeralStoreLike {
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

// Fails exactly one matching write, then lets everything through (so the repair's own writes succeed).
// Interceptors see values, not keys, hence the value predicates. Entry processors go through them too
// (phase #2 spike).
internal class FailOnce(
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

internal fun Any?.named(name: String) = this is TestNode && this.name == name
internal fun Any?.hasNeighbor(nid: NodeId) = this is AdjacencyValue && entries.any { it.neighborId == nid }
