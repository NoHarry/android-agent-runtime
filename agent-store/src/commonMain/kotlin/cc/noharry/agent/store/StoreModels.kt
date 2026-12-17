@file:UseSerializers(SessionIdSerializer::class, TurnIdSerializer::class)

package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** Event to append atomically as part of a [SessionChange]. */
@ExperimentalAgentRuntimeApi @Serializable
data class PendingEvent(
    val streamId: StreamId,
    val type: String,
    val payloadJson: String,
    val turnId: TurnId? = null,
    val spanId: String? = null,
    val recordedAtEpochMillis: Long,
) {
    init {
        require(type.isNotBlank()) { "PendingEvent type must not be blank." }
        require(spanId == null || spanId.isNotBlank()) { "PendingEvent spanId must not be blank." }
    }
}

/** Durable event committed to [streamId]. Sequence numbers ([seq]) are 1-based and contiguous (`0L` = empty). */
@ExperimentalAgentRuntimeApi @Serializable
data class StoredEvent(
    val streamId: StreamId,
    val seq: Long,
    val treeRevision: Long,
    val turnId: TurnId? = null,
    val spanId: String? = null,
    val type: String,
    val recordedAtEpochMillis: Long,
    val payloadJson: String,
) {
    init {
        require(seq >= 1L) { "StoredEvent seq must be >= 1." }
        require(treeRevision >= 1L) { "StoredEvent treeRevision must be >= 1." }
        require(type.isNotBlank()) { "StoredEvent type must not be blank." }
    }
}

/** Opaque handle to a published binary object within a tree stream. */
@ExperimentalAgentRuntimeApi @Serializable
data class ObjectRef(
    val objectId: ObjectId,
    val length: Long,
    val sha256: String,
    val mediaType: String,
) {
    init {
        require(length in 0L..StoreLimits.MAX_OBJECT_BYTES) { "ObjectRef length exceeds limit." }
        require(isLowercaseSha256(sha256)) { "ObjectRef sha256 must be 64 lowercase hex characters." }
        require(mediaType.isNotBlank()) { "ObjectRef mediaType must not be blank." }
    }
}

/** Binary object publication attached to a [SessionChange]: either inline bytes or previously staged chunks. */
@ExperimentalAgentRuntimeApi
sealed interface PendingObject {
    val objectId: ObjectId
    val streamId: StreamId
    val mediaType: String
    val expectedSha256: String?

    @ExperimentalAgentRuntimeApi
    class Inline(
        override val objectId: ObjectId,
        override val streamId: StreamId,
        override val mediaType: String,
        bytes: ByteArray,
        override val expectedSha256: String? = null,
    ) : PendingObject {
        val bytes: ByteArray = bytes.copyOf()
        init {
            require(mediaType.isNotBlank()) { "PendingObject mediaType must not be blank." }
            require(this.bytes.size.toLong() <= StoreLimits.MAX_OBJECT_BYTES) { "Inline object exceeds limit." }
            require(expectedSha256 == null || isLowercaseSha256(expectedSha256)) { "Invalid expectedSha256." }
        }
        override fun equals(other: Any?): Boolean = other is Inline && objectId == other.objectId &&
            streamId == other.streamId && mediaType == other.mediaType &&
            bytes.contentEquals(other.bytes) && expectedSha256 == other.expectedSha256
        override fun hashCode(): Int =
            listOf(objectId, streamId, mediaType, expectedSha256).hashCode() * 31 + bytes.contentHashCode()
    }

    @ExperimentalAgentRuntimeApi
    data class Staged(
        override val objectId: ObjectId,
        override val streamId: StreamId,
        override val mediaType: String,
        val totalLength: Long,
        override val expectedSha256: String? = null,
    ) : PendingObject {
        init {
            require(mediaType.isNotBlank()) { "PendingObject mediaType must not be blank." }
            require(totalLength in 0L..StoreLimits.MAX_OBJECT_BYTES) { "Staged totalLength exceeds limit." }
            require(expectedSha256 == null || isLowercaseSha256(expectedSha256)) { "Invalid expectedSha256." }
        }
    }
}

@ExperimentalAgentRuntimeApi @Serializable
enum class WorkStatus { PENDING, CLAIMED, CONSUMED, COMPLETED, CANCELLED }

/** Durable work or delivery item queued inside a tree or host store. */
@ExperimentalAgentRuntimeApi @Serializable
data class WorkItem(
    val deliveryId: DeliveryId,
    val treeId: TreeId,
    val targetStreamId: StreamId,
    val kind: String,
    val payloadJson: String,
    val status: WorkStatus,
    val claimToken: String? = null,
    val claimedBy: String? = null,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)

/** Atomic state transition on a [WorkItem] included in a [SessionChange]. */
@ExperimentalAgentRuntimeApi @Serializable
sealed interface WorkChange {
    val deliveryId: DeliveryId
    val recordedAtEpochMillis: Long

    @ExperimentalAgentRuntimeApi @Serializable
    data class Enqueue(
        override val deliveryId: DeliveryId,
        val targetStreamId: StreamId,
        val kind: String,
        val payloadJson: String,
        override val recordedAtEpochMillis: Long,
    ) : WorkChange {
        init { require(kind.isNotBlank()) { "WorkChange.Enqueue kind must not be blank." } }
    }

    @ExperimentalAgentRuntimeApi @Serializable
    data class Claim(
        override val deliveryId: DeliveryId,
        val claimToken: String,
        val claimedBy: String,
        override val recordedAtEpochMillis: Long,
    ) : WorkChange {
        init {
            require(claimToken.isNotBlank()) { "WorkChange.Claim claimToken must not be blank." }
            require(claimedBy.isNotBlank()) { "WorkChange.Claim claimedBy must not be blank." }
        }
    }

    @ExperimentalAgentRuntimeApi @Serializable
    data class Consume(
        override val deliveryId: DeliveryId,
        val claimToken: String? = null,
        override val recordedAtEpochMillis: Long,
    ) : WorkChange

    @ExperimentalAgentRuntimeApi @Serializable
    data class Complete(
        override val deliveryId: DeliveryId,
        val claimToken: String? = null,
        override val recordedAtEpochMillis: Long,
    ) : WorkChange

    @ExperimentalAgentRuntimeApi @Serializable
    data class Cancel(
        override val deliveryId: DeliveryId,
        val reason: String? = null,
        override val recordedAtEpochMillis: Long,
    ) : WorkChange
}

/** Authoritative persisted metadata record for a session within a tree. */
@ExperimentalAgentRuntimeApi @Serializable
data class SessionSummaryRecord(
    val sessionId: SessionId,
    val treeId: TreeId,
    val parentSessionId: SessionId? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val userTitleSet: Boolean = false,
    val pinned: Boolean = false,
    val headSeq: Long = 0L,
    val treeRevision: Long = 0L,
    val createdAtEpochMillis: Long = 0L,
    val updatedAtEpochMillis: Long = 0L,
    val deleted: Boolean = false,
)

/** Child or secondary session metadata created atomically during a [SessionChange] commit. */
@ExperimentalAgentRuntimeApi @Serializable
data class NewSessionSummary(
    val sessionId: SessionId,
    val parentSessionId: SessionId? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val userTitleSet: Boolean = false,
    val pinned: Boolean = false,
    val createdAtEpochMillis: Long = 0L,
)

/** Authoritative metadata mutation applied atomically on commit (user titles outrank auto-generated titles). */
@ExperimentalAgentRuntimeApi @Serializable
data class SummaryPatch(
    val sessionId: SessionId? = null,
    val alias: String? = null,
    val workspaceId: String? = null,
    val title: String? = null,
    val titleIsUserSet: Boolean = false,
    val clearTitle: Boolean = false,
    val pinned: Boolean? = null,
    val updatedAtEpochMillis: Long? = null,
    val createdSessions: List<NewSessionSummary> = emptyList(),
    val additionalPatches: List<SummaryPatch> = emptyList(),
)

/** Filter and deterministic keyset pagination query for [SessionStore.listSessions]. */
@ExperimentalAgentRuntimeApi
data class SessionQuery(
    val workspaceId: String? = null,
    val treeId: TreeId? = null,
    val parentSessionId: SessionId? = null,
    val alias: String? = null,
    val includeSubagents: Boolean = true,
    val includeDeleted: Boolean = false,
    val pinnedFirst: Boolean = true,
    val cursor: String? = null,
    val limit: Int = DEFAULT_LIMIT,
) {
    init {
        require(limit > 0) { "SessionQuery limit must be positive." }
        require(cursor == null || cursor.isNotBlank()) { "SessionQuery cursor must not be blank." }
    }
    companion object { const val DEFAULT_LIMIT: Int = 50 }
}

/** One page of [SessionSummaryRecord] entries with explicit [partial] catalog coverage flag. */
@ExperimentalAgentRuntimeApi
data class SessionPage(
    val items: List<SessionSummaryRecord>,
    val nextCursor: String? = null,
    val partial: Boolean = false,
)

internal fun isLowercaseSha256(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
