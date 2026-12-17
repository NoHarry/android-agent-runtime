package cc.noharry.agent.store.file.codec

import cc.noharry.agent.store.StoreLimits

/** Locked `.flog` Format v1 binary wire constants (`docs/design/flog-storage-engine.md`). */
internal object FlogWireFormat {
    const val MAGIC_FLOG: Int = 0x464C4F47 // "FLOG"
    const val MAGIC_GOLF: Int = 0x474F4C46 // "GOLF"
    const val MAGIC_PUB: Int = 0x50554221 // "PUB!"
    const val MAGIC_LOCK_EPOCH: Int = 0x454C434B // "ELCK"
    const val FORMAT_VERSION_V1: Int = 1

    const val FRAME_HEADER_BYTES: Int = 64
    const val FRAME_TRAILER_BYTES: Int = 12
    const val PUB_MARKER_BYTES: Int = 16
    const val LOCK_EPOCH_BYTES: Int = 16
    const val SECTOR_ALIGN_BYTES: Int = 4_096
    const val TAIL_PROBE_BYTES: Int = 4_096
    const val TAIL_SUMMARY_INTERVAL: Int = 32
    const val MAX_TRAILING_PAD_LEN: Int = SECTOR_ALIGN_BYTES - 1

    const val MAX_DATA_CHUNK_BYTES: Int = StoreLimits.DEFAULT_CHUNK_BYTES // 256 KiB
    const val MAX_OBJECT_BYTES: Long = StoreLimits.MAX_OBJECT_BYTES // 16 MiB
    const val MAX_COMMIT_PAYLOAD_BYTES: Int = 4 * 1024 * 1024 // 4 MiB
    const val MAX_DATA_FRAME_PAYLOAD_BYTES: Int = MAX_DATA_CHUNK_BYTES + 4_096 // 260 KiB

    const val FRAME_KIND_COMMIT: Byte = 0x01
    const val FRAME_KIND_DATA: Byte = 0x02
    const val FRAME_KIND_TAIL_SUMMARY: Byte = 0x03

    const val CODEC_RAW: Byte = 0x00
    const val CODEC_DEFLATE: Byte = 0x01

    const val FLAG_BARRIER: Int = 0x0001
    const val FLAG_HAS_SUMMARY_DELTA: Int = 0x0002
    const val FLAG_TOMBSTONE: Int = 0x0004
    const val FLAG_HAS_OBJECT_REFS: Int = 0x0008
    const val FLAG_HOST_STREAM: Int = 0x0010
    const val KNOWN_FLAGS_MASK: Int = 0x001F

    const val AUTHORITY_TREE_OWNER: Byte = 0x01
    const val AUTHORITY_HOST_OWNER: Byte = 0x02
    const val AUTHORITY_INGRESS: Byte = 0x03
    const val AUTHORITY_SYSTEM_CREATE: Byte = 0x04
    const val AUTHORITY_SYSTEM_DELETE: Byte = 0x05

    const val EVENT_DIR_ENTRY_BYTES: Int = 20
    const val MAX_SUMMARY_PATCH_DEPTH: Int = 4

    fun maxPayloadBytesForKind(frameKind: Byte): Int = when (frameKind) {
        FRAME_KIND_COMMIT, FRAME_KIND_TAIL_SUMMARY -> MAX_COMMIT_PAYLOAD_BYTES
        FRAME_KIND_DATA -> MAX_DATA_FRAME_PAYLOAD_BYTES
        else -> 0
    }
}

/** Raised when decoding a corrupt or malformed `.flog` payload. */
internal class FlogCodecException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Fixed 64-byte frame header (big-endian, naturally aligned). */
internal data class FlogFrameHeader(
    val formatVersion: Int,
    val frameKind: Byte,
    val codec: Byte,
    val flags: Int,
    val trailingPadLen: Int,
    val payloadLen: Int,
    val treeIdHash: ByteArray,
    val treeRevision: Long,
    val ownerEpoch: Long,
    val prevFrameOffset: Long,
    val uncompressedLen: Int,
    val headerChecksum: Int,
) {
    val frameLen: Int get() = FlogWireFormat.FRAME_HEADER_BYTES + payloadLen + trailingPadLen + FlogWireFormat.FRAME_TRAILER_BYTES
    val isBarrier: Boolean get() = (flags and FlogWireFormat.FLAG_BARRIER) != 0
    val hasSummaryDelta: Boolean get() = (flags and FlogWireFormat.FLAG_HAS_SUMMARY_DELTA) != 0
    val isTombstone: Boolean get() = (flags and FlogWireFormat.FLAG_TOMBSTONE) != 0
    val hasObjectRefs: Boolean get() = (flags and FlogWireFormat.FLAG_HAS_OBJECT_REFS) != 0
    val isHostStream: Boolean get() = (flags and FlogWireFormat.FLAG_HOST_STREAM) != 0

    override fun equals(other: Any?): Boolean = other is FlogFrameHeader &&
        formatVersion == other.formatVersion && frameKind == other.frameKind && codec == other.codec &&
        flags == other.flags && trailingPadLen == other.trailingPadLen && payloadLen == other.payloadLen &&
        treeIdHash.contentEquals(other.treeIdHash) && treeRevision == other.treeRevision &&
        ownerEpoch == other.ownerEpoch && prevFrameOffset == other.prevFrameOffset &&
        uncompressedLen == other.uncompressedLen && headerChecksum == other.headerChecksum

    override fun hashCode(): Int {
        var r = formatVersion
        r = 31 * r + frameKind; r = 31 * r + codec; r = 31 * r + flags; r = 31 * r + trailingPadLen
        r = 31 * r + payloadLen; r = 31 * r + treeIdHash.contentHashCode(); r = 31 * r + treeRevision.hashCode()
        r = 31 * r + ownerEpoch.hashCode(); r = 31 * r + prevFrameOffset.hashCode()
        r = 31 * r + uncompressedLen; r = 31 * r + headerChecksum
        return r
    }
}

internal data class FlogFrameTrailer(val payloadChecksum: Int, val frameLen: Int, val endMagic: Int)
internal data class FlogPubMarker(val revision: Long, val boundChecksum: Int)
internal class EncodedFrame(val bytes: ByteArray, val header: FlogFrameHeader, val payloadChecksum: Int)

internal class DecodedFrame(
    val fileOffset: Long,
    val header: FlogFrameHeader,
    val payload: ByteArray,
    val trailer: FlogFrameTrailer,
) {
    val endOffset: Long get() = fileOffset + header.frameLen.toLong()
}

internal sealed interface HeaderDecodeResult {
    data class Ok(val header: FlogFrameHeader) : HeaderDecodeResult
    data object Incomplete : HeaderDecodeResult
    data object BadMagic : HeaderDecodeResult
    data class BadChecksum(val expected: Int, val actual: Int) : HeaderDecodeResult
    data class UnsupportedFormat(val reason: String) : HeaderDecodeResult
}

internal sealed interface FrameDecodeResult {
    data class Ok(val frame: DecodedFrame) : FrameDecodeResult
    data class Incomplete(val reason: String) : FrameDecodeResult
    data class Corrupt(val reason: String, val headerValid: Boolean) : FrameDecodeResult
    data class UnsupportedFormat(val reason: String) : FrameDecodeResult
}

internal sealed interface PubDecodeResult {
    data class Valid(val marker: FlogPubMarker) : PubDecodeResult
    data object NotPub : PubDecodeResult
    data object Incomplete : PubDecodeResult
    data class InvalidBinding(val reason: String) : PubDecodeResult
}
