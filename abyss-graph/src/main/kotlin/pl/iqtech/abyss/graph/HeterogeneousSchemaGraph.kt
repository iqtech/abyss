package pl.iqtech.abyss.graph

import arrow.core.Either
import arrow.core.left
import com.hazelcast.core.HazelcastInstance
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule
import pl.iqtech.abyss.store.api.AbyssEphemeralStoreLike
import pl.iqtech.abyss.store.api.AbyssError
import pl.iqtech.abyss.store.api.AbyssStoreLike
import pl.iqtech.abyss.store.api.KeyAdapter
import pl.iqtech.abyss.store.api.NodeId
import pl.iqtech.abyss.store.api.NodeKey
import pl.iqtech.abyss.store.api.NodeLike
import pl.iqtech.abyss.store.api.EdgeLike
import pl.iqtech.abyss.store.api.SchemaKeyAdapter
import pl.iqtech.abyss.store.api.SchemaTag
import pl.iqtech.abyss.store.api.SchemaTagWidth
import kotlin.reflect.KClass
import kotlin.time.Duration

/**
 * Container hosting multiple typed [AbyssGraphSchema] views over one shared [AbyssSchemaWorker],
 * where every registered schema's EdgeAdapter is re-derived per key from the self-describing NodeId
 * header (TODO 1.19: today's general case — contrast [HomogeneousSchemaGraph], which computes one
 * fixed descriptor once instead).
 *
 * There is no tag→schema registry: every [NodeId] self-describes (tag width + kind + tag), so the
 * worker derives what it needs per key and routing is a pure function of the NodeId. [register] hands
 * back a typed facade the caller holds; the container keeps only the set of registered tags for
 * duplicate-registration and cross-edge integrity guards.
 *
 * Cross-schema edges live in the SAME shared edges/adjacency maps as intra-schema edges (their tagged
 * endpoints self-describe: `fromTag != toTag`), so `outgoing<E>()`/`incoming<E>()` reach them as
 * ordinary hops. They are gated by [allowCrossSchemaEdges] and persist through the same stores as an
 * ordinary edge (`worker.transaction`/`worker.ephemeral`) — see [transaction] and [addCrossEdge].
 */
class HeterogeneousSchemaGraph(
    hazelcast: HazelcastInstance,
    val tagWidth: SchemaTagWidth = SchemaTagWidth.BYTE,
    nodesMapName: String = "abyss-nodes",
    edgesMapName: String = "abyss-edges",
    edgesAdjacencyMapName: String = "$edgesMapName-adjacency",
    private val allowCrossSchemaEdges: Boolean = false,
    persistentStore: AbyssStoreLike? = null,
    ephemeralStore: AbyssEphemeralStoreLike? = null,
    asyncCachePopulation: Boolean = false,
    module: SerializersModule = EmptySerializersModule(),
    adjacencyShardCount: Int = 16,
    hopFanoutParallelism: Int = 256,
    evictionVerifiedExternally: Boolean = false,
    metrics: AbyssMetrics = AbyssMetrics.NONE,
) : NodeIdEngine {

    init { require(tagWidth != SchemaTagWidth.NONE) { "tagWidth must be tagged; use SingleSchemaGraph for untagged single-schema graphs" } }

    private val worker = AbyssSchemaWorker(
        hazelcast, nodesMapName, edgesMapName, edgesAdjacencyMapName, persistentStore, ephemeralStore, asyncCachePopulation,
        HeterogeneousSchemaResolution, module, adjacencyShardCount, hopFanoutParallelism, evictionVerifiedExternally, metrics,
    )

    private val registeredTags = mutableSetOf<SchemaTag>()

    fun <ID> register(tag: SchemaTag, adapter: KeyAdapter<ID>): AbyssGraphSchema<ID> {
        require(registeredTags.add(tag)) { "Schema tag $tag already registered" }
        val tagged = SchemaKeyAdapter(tag, tagWidth, adapter)
        return AbyssGraphSchema(tagged, worker).also {
            it.traversalEngine = this
            it.crossEdgeGate = ::crossEdgeGateFailure
            it.crossEdgeTagCheck = ::tagCheckFailure
        }
    }

    // --- NodeIdEngine: the shared worker self-resolves each NodeId (cross-schema edges share the maps) -

    override suspend fun nodeAt(nid: NodeId): NodeLike<*>? = worker.nodeAt(nid)
    override suspend fun nodesAt(ids: Collection<NodeId>): Map<NodeId, NodeLike<*>> = worker.nodesAt(ids)
    override fun outAt(nid: NodeId, type: String?, needValue: Boolean, includeEphemeral: Boolean): Flow<Hop> = worker.outAt(nid, type, needValue, includeEphemeral)
    override fun inAt(nid: NodeId, type: String?, needValue: Boolean): Flow<Hop> = worker.inAt(nid, type, needValue)
    override suspend fun resolveEdges(hops: List<Hop>): Map<Hop, EdgeLike<*, *>> = worker.resolveEdges(hops)
    override fun allNodeIdsRaw(): Flow<NodeId> = worker.allNodeIdsRaw()
    override val hopDispatcher: CoroutineDispatcher get() = worker.hopDispatcher

    // Admin/orphan-sweep scan (TODO 1.23) — container-level, raw NodeId, unscoped by schema tag
    // (deliberately different from allNodeIdsRaw()'s per-schema scoping — this is a cross-tenant
    // admin sweep over every schema registered on this container).
    fun scanNodeIds(tag: String? = null, parallelism: Int = 4): Flow<NodeId> = worker.scanNodeIds(tag, parallelism)
    fun scanEdgeIds(parallelism: Int = 4): Flow<Pair<NodeId, NodeId>> = worker.scanEdgeIds(parallelism)

    // --- Cross-schema edges. NodeId-level, in the shared edge/adjacency maps, routed through the SAME
    // worker.transaction/worker.ephemeral pipeline as ordinary node/edge ops — atomic, persisted
    // through the same stores, endpoint-existence + @EdgeConstraint checked for free. -------------

    // Batch of on(schema).addNode/addEdge/etc plus addCrossEdge/removeCrossEdge calls, committed as
    // one atomic worker.transaction — the container-level counterpart of a per-schema transaction{},
    // able to span every schema registered on this container in one commit.
    suspend fun transaction(checkIntegrity: Boolean = true, block: suspend MultiSchemaTransactionLike.() -> Unit): Either<AbyssError, Unit> {
        val buffer = MultiSchemaTransactionBuffer(this)
        try { buffer.block() } catch (e: Throwable) { return e.toAbyssError().left() }

        val crossOps = buffer.crossOps
        if (crossOps.isNotEmpty()) {
            crossEdgeGateFailure()?.let { return it.left() }
            if (checkIntegrity) {
                for (op in crossOps) {
                    val (fromNid, toNid) = op.endpoints(tagWidth, headerless = false)
                    tagCheckFailure(fromNid, toNid)?.let { return it.left() }
                }
            }
        }

        val ops = buffer.schemaBuffers.entries.flatMap { (schema, buf) -> schema.toNodeOps(buf.ops) } +
            crossOps.map { it.toNodeOp(tagWidth, headerless = false) }
        return worker.transaction(ops, checkIntegrity)
    }

    // Raw NodeId escape hatch (no @CrossSchemaEdge required) — kept for schemas without a static tag.
    suspend fun addCrossEdge(edge: EdgeLike<NodeId, NodeId>, tags: Set<String> = emptySet(), checkIntegrity: Boolean = true): Either<AbyssError, Unit> {
        crossEdgeGateFailure()?.let { return it.left() }
        if (checkIntegrity) tagCheckFailure(edge.fromId, edge.toId)?.let { return it.left() }
        return worker.transaction(listOf(NodeOp.AddEdge(edge.fromId, edge.toId, edge, null, tags)), checkIntegrity)
    }

    // Ephemeral (TTL) cross edge — same gate and tag check, routes to the ephemeral store instead.
    suspend fun addCrossEdge(edge: EdgeLike<NodeId, NodeId>, ttl: Duration, tags: Set<String> = emptySet(), checkIntegrity: Boolean = true): Either<AbyssError, Unit> {
        crossEdgeGateFailure()?.let { return it.left() }
        if (checkIntegrity) tagCheckFailure(edge.fromId, edge.toId)?.let { return it.left() }
        return worker.ephemeral(listOf(NodeOp.AddEdge(edge.fromId, edge.toId, edge, ttl, tags)), checkIntegrity)
    }

    suspend fun removeCrossEdge(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Unit> =
        worker.transaction(listOf(NodeOp.RemoveEdge(fromId, toId, type)), checkIntegrity = false)

    // Existence reads — ungated (like removeCrossEdge). A schema's own edgeExists can't see a cross edge:
    // it would encode toId with its own tag, not the other endpoint's.
    suspend fun crossEdgeExists(fromId: NodeId, toId: NodeId, type: String): Either<AbyssError, Boolean> =
        Either.catch { worker.edgeExists(fromId, toId, type) }.mapLeft { it.toAbyssError() }

    suspend fun crossEdgeExists(edgeClass: KClass<out EdgeLike<*, *>>, fromId: Any?, toId: Any?): Either<AbyssError, Boolean> =
        Either.catch {
            val (f, t) = crossSchemaEndpoints(edgeClass, fromId, toId, tagWidth, headerless = false)
            worker.edgeExists(f, t, crossSchemaEdgeType(edgeClass))
        }.mapLeft { it.toAbyssError() }

    suspend inline fun <reified E : EdgeLike<*, *>> crossEdgeExists(fromId: Any?, toId: Any?): Either<AbyssError, Boolean> =
        crossEdgeExists(E::class, fromId, toId)

    // Unconditional (not gated by checkIntegrity) — matches the pre-existing addCrossEdge asymmetry.
    private fun crossEdgeGateFailure(): AbyssError? =
        if (!allowCrossSchemaEdges) AbyssError.IntegrityError("Cross-schema edges are disabled (allowCrossSchemaEdges=false)") else null

    private fun tagCheckFailure(fromNid: NodeId, toNid: NodeId): AbyssError? {
        val fromTag = schemaTagOf(fromNid) ?: return AbyssError.IntegrityError("Cross-edge: fromId $fromNid has no valid schema tag")
        if (fromTag !in registeredTags) return AbyssError.IntegrityError("Cross-edge: fromId schema tag $fromTag not registered")
        val toTag = schemaTagOf(toNid) ?: return AbyssError.IntegrityError("Cross-edge: toId $toNid has no valid schema tag")
        if (toTag !in registeredTags) return AbyssError.IntegrityError("Cross-edge: toId schema tag $toTag not registered")
        return null
    }

    private fun schemaTagOf(nid: NodeId): SchemaTag? =
        if (nid.bytes.isNotEmpty() && NodeKey.width(nid) != SchemaTagWidth.NONE) NodeKey.tag(nid) else null
}
