@file:UseSerializers(SessionIdSerializer::class, TurnIdSerializer::class)

package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** Parameters for creating a new session tree and its root session summary. */
@ExperimentalAgentRuntimeApi
data class CreateTreeRequest(
    val treeId: TreeId,
    val rootSessionId: SessionId,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val userTitleSet: Boolean = false,
    val pinned: Boolean = false,
    val createdAtEpochMillis: Long = 0L,
) {
    init {
        require(alias == null || alias.isNotBlank()) { "alias must not be blank." }
        require(workspaceId == null || workspaceId.isNotBlank()) { "workspaceId must not be blank." }
    }
}

@ExperimentalAgentRuntimeApi
sealed interface CreateTreeResult {
    @ExperimentalAgentRuntimeApi data class Created(val summary: SessionSummaryRecord) : CreateTreeResult
    @ExperimentalAgentRuntimeApi data class AlreadyExists(val treeId: TreeId) : CreateTreeResult
    @ExperimentalAgentRuntimeApi data class Tombstoned(val treeId: TreeId) : CreateTreeResult
    @ExperimentalAgentRuntimeApi data class Conflict(val reason: String) : CreateTreeResult
}

/** Active-only exclusive ownership lease over a session tree, fenced by monotonic [epoch]. */
@ExperimentalAgentRuntimeApi
interface TreeLease {
    val treeId: TreeId
    val epoch: Long
    suspend fun release()
}

@ExperimentalAgentRuntimeApi
sealed interface AcquireResult {
    @ExperimentalAgentRuntimeApi data class Acquired(val lease: TreeLease) : AcquireResult
    @ExperimentalAgentRuntimeApi data class Busy(val holderHint: String? = null) : AcquireResult
    @ExperimentalAgentRuntimeApi data object Deleted : AcquireResult
    @ExperimentalAgentRuntimeApi data class Corrupt(val reason: String) : AcquireResult
}

/** Durable idempotency receipt persisted atomically alongside a committed [SessionChange]. */
@ExperimentalAgentRuntimeApi @Serializable
data class OperationReceipt(
    val operationId: OperationId,
    val inputDigest: String,
    val treeId: TreeId,
    val treeRevision: Long,
    val assignedSeqs: Map<StreamId, Long>,
    val publishedObjects: List<ObjectRef> = emptyList(),
    val committedAtEpochMillis: Long,
)

/** One atomic storage transaction applied to a tree or host stream. */
@ExperimentalAgentRuntimeApi
data class SessionChange(
    val operationId: OperationId,
    val inputDigest: String,
    val authority: WriteAuthority,
    val durability: DurabilityMode = DurabilityMode.BARRIER_SYNC,
    val expectedHeads: Map<StreamId, Long> = emptyMap(),
    val events: List<PendingEvent> = emptyList(),
    val objects: List<PendingObject> = emptyList(),
    val work: List<WorkChange> = emptyList(),
    val summaryPatch: SummaryPatch? = null,
    val committedAtEpochMillis: Long = 0L,
) {
    init { require(inputDigest.isNotBlank()) { "inputDigest must not be blank." } }
}

@ExperimentalAgentRuntimeApi
sealed interface CommitResult {
    @ExperimentalAgentRuntimeApi data class Committed(
        val treeRevision: Long,
        val assignedSeqs: Map<StreamId, Long>,
        val receipt: OperationReceipt,
    ) : CommitResult
    @ExperimentalAgentRuntimeApi data class Duplicate(val receipt: OperationReceipt) : CommitResult
    @ExperimentalAgentRuntimeApi data class Conflict(val reason: String) : CommitResult
    @ExperimentalAgentRuntimeApi data class StaleEpoch(val currentEpoch: Long) : CommitResult
    @ExperimentalAgentRuntimeApi data object StoreBusy : CommitResult
    @ExperimentalAgentRuntimeApi data class Corrupt(val reason: String) : CommitResult
}

@ExperimentalAgentRuntimeApi
sealed interface StageChunkResult {
    @ExperimentalAgentRuntimeApi data class Staged(val objectId: ObjectId, val chunkIndex: Int, val byteCount: Int) : StageChunkResult
    @ExperimentalAgentRuntimeApi data class StaleEpoch(val currentEpoch: Long) : StageChunkResult
    @ExperimentalAgentRuntimeApi data class Conflict(val reason: String) : StageChunkResult
    @ExperimentalAgentRuntimeApi data class Corrupt(val reason: String) : StageChunkResult
}

@ExperimentalAgentRuntimeApi
sealed interface DeleteTreeResult {
    @ExperimentalAgentRuntimeApi data class Deleted(val treeId: TreeId) : DeleteTreeResult
    @ExperimentalAgentRuntimeApi data object NotFound : DeleteTreeResult
    @ExperimentalAgentRuntimeApi data class StaleEpoch(val currentEpoch: Long) : DeleteTreeResult
    @ExperimentalAgentRuntimeApi data class Busy(val holderHint: String? = null) : DeleteTreeResult
}

/**
 * Storage-neutral persistence SPI for single-owner session trees, host streams, work queues, and stream-scoped objects.
 * Listing and read operations never acquire a [TreeLease].
 */
@ExperimentalAgentRuntimeApi
interface SessionStore {
    suspend fun createTree(request: CreateTreeRequest): CreateTreeResult
    suspend fun acquire(treeId: TreeId, holderHint: String? = null): AcquireResult
    suspend fun loadEvents(
        treeId: TreeId,
        streamId: StreamId,
        afterSeq: Long = 0L,
        turnId: TurnId? = null,
        limit: Int? = null,
    ): List<StoredEvent>
    suspend fun readEvent(treeId: TreeId, streamId: StreamId, seq: Long): StoredEvent?
    suspend fun listSessions(query: SessionQuery = SessionQuery()): SessionPage
    suspend fun getSummary(sessionId: SessionId, includeDeleted: Boolean = false): SessionSummaryRecord?
    suspend fun commit(treeId: TreeId, change: SessionChange): CommitResult
    suspend fun receipt(treeId: TreeId, operationId: OperationId): OperationReceipt?
    suspend fun stageObjectChunk(
        treeId: TreeId,
        authority: WriteAuthority,
        streamId: StreamId,
        objectId: ObjectId,
        chunkIndex: Int,
        data: ByteArray,
    ): StageChunkResult
    suspend fun readObject(treeId: TreeId, streamId: StreamId, objectId: ObjectId): ByteArray?
    suspend fun listPendingWork(treeId: TreeId, targetStreamId: StreamId? = null): List<WorkItem>
    suspend fun deleteTree(
        treeId: TreeId,
        authority: WriteAuthority? = null,
        deletedAtEpochMillis: Long = 0L,
    ): DeleteTreeResult
    suspend fun close()
}
