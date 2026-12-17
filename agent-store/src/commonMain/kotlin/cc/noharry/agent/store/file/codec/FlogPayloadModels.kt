package cc.noharry.agent.store.file.codec

import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.WorkChange

/** Inline binary object slice stored in a `DATA` frame (`<= 256 KiB` raw bytes). */
internal class DataChunkPayload(
    val streamId: StreamId,
    val objectId: ObjectId,
    val logicalChunkIndex: Int,
    val sliceIndex: Int,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is DataChunkPayload &&
        streamId == other.streamId &&
        objectId == other.objectId &&
        logicalChunkIndex == other.logicalChunkIndex &&
        sliceIndex == other.sliceIndex &&
        data.contentEquals(other.data)

    override fun hashCode(): Int {
        var r = streamId.hashCode()
        r = 31 * r + objectId.hashCode()
        r = 31 * r + logicalChunkIndex
        r = 31 * r + sliceIndex
        r = 31 * r + data.contentHashCode()
        return r
    }
}

/** Per-stream head transition verified and persisted in a `COMMIT` frame. */
internal data class CommitHeadEntry(
    val streamId: StreamId,
    val expectedSeq: Long,
    val newHeadSeq: Long,
)

/** Relative payload pointer for O(1) `readEvent` seek within a `COMMIT` frame. */
internal data class EventDirectoryEntry(
    val streamId: StreamId,
    val seq: Long,
    val relOffsetInPayload: Int,
    val byteLen: Int,
)

/** Physical locator pointing to one inline `DATA` frame inside the same `.flog`. */
internal data class ObjectSliceLocator(
    val dataFrameOffset: Long,
    val byteLen: Int,
    val chunkCrc32c: Int,
)

/** Stream-scoped published object manifest stored inside a `COMMIT` frame. */
internal data class ObjectManifestEntry(
    val streamId: StreamId,
    val objectId: ObjectId,
    val mediaType: String,
    val totalLength: Long,
    val sha256Hex: String,
    val slices: List<ObjectSliceLocator>,
)

/** Decoded or encodable payload of a `COMMIT` frame (`frameKind = 0x01`). */
internal data class CommitPayload(
    val committedAtEpochMillis: Long,
    val lastSummaryOffset: Long,
    val operationId: OperationId,
    val inputDigest: String,
    val authorityKind: Byte,
    val heads: List<CommitHeadEntry> = emptyList(),
    val events: List<StoredEvent> = emptyList(),
    val eventDirectory: List<EventDirectoryEntry> = emptyList(),
    val objectManifests: List<ObjectManifestEntry> = emptyList(),
    val workChanges: List<WorkChange> = emptyList(),
    val summaryPatch: SummaryPatch? = null,
    val markDeleted: Boolean = false,
)

/** Encoded `COMMIT` payload bytes paired with computed per-event byte offsets. */
internal class EncodedCommitPayload(
    val bytes: ByteArray,
    val eventDirectory: List<EventDirectoryEntry>,
)

/** Stream sequence window covered between `prevSummaryOffset` and `lastCommitFrameOffset`. */
internal data class TailSummaryWindow(
    val streamId: StreamId,
    val firstSeq: Long,
    val lastSeq: Long,
    val firstCommitOffset: Long,
)

/** Self-contained `TAIL_SUMMARY` checkpoint payload (`frameKind = 0x03`). */
internal data class TailSummaryPayload(
    val writtenAtEpochMillis: Long,
    val lastCommitFrameOffset: Long,
    val prevSummaryOffset: Long,
    val pendingWorkCount: Int,
    val summaries: List<SessionSummaryRecord>,
    val windows: List<TailSummaryWindow>,
)
