package cc.noharry.agent.store.file.engine

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.DecodedFrame
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogHashing
import cc.noharry.agent.store.file.codec.FlogPayloadCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.codec.FrameDecodeResult
import cc.noharry.agent.store.file.codec.ObjectManifestEntry
import cc.noharry.agent.store.file.codec.PubDecodeResult
import cc.noharry.agent.store.file.codec.StreamingSha256
import cc.noharry.agent.store.file.codec.getIntBe
import cc.noharry.agent.store.file.platform.PlatformReadChannel
import cc.noharry.agent.store.file.platform.StorageIoException

internal sealed interface TailProbeResult {
    data class Summaries(val summaries: List<SessionSummaryRecord>, val treeRevision: Long) : TailProbeResult
    data object NeedFullScan : TailProbeResult
    data class Corrupt(val reason: String) : TailProbeResult
}

internal sealed interface SkipListReadResult {
    data class Found(val event: StoredEvent) : SkipListReadResult
    data object Deleted : SkipListReadResult
    data object Fallback : SkipListReadResult
}

private val EMPTY_OBJECT_SHA256: String = FlogHashing.sha256Hex(ByteArray(0))

/** Read-only 1-`pread` tail-summary probe, cold `TAIL_SUMMARY` skip-list event seek, and verified object reader. */
internal object FlogTailProbe {
    fun probeTailSummaries(ch: PlatformReadChannel, treeId: TreeId, requirePublished: Boolean): TailProbeResult {
        val tail = readVerifiedTailFrame(ch, requirePublished) ?: return TailProbeResult.NeedFullScan
        if (!tail.header.treeIdHash.contentEquals(FlogHashing.treeIdHash16(treeId))) return TailProbeResult.Corrupt("CHAIN_BROKEN: treeIdHash mismatch.")
        return when (tail.header.frameKind) {
            FlogWireFormat.FRAME_KIND_TAIL_SUMMARY -> runCatching { FlogPayloadCodec.decodeTailSummaryPayload(tail.payload) }.getOrNull()
                ?.let { TailProbeResult.Summaries(it.summaries, tail.header.treeRevision) } ?: TailProbeResult.NeedFullScan
            FlogWireFormat.FRAME_KIND_COMMIT -> {
                val c = runCatching { FlogPayloadCodec.decodeCommitPayload(tail.payload, tail.header.treeRevision) }.getOrNull()
                    ?: return TailProbeResult.NeedFullScan
                if (c.lastSummaryOffset >= 0L) foldFromLastSummary(ch, treeId, c.lastSummaryOffset, tail.endOffset, requirePublished)
                else TailProbeResult.NeedFullScan
            }
            else -> TailProbeResult.NeedFullScan
        }
    }

    private fun readVerifiedTailFrame(ch: PlatformReadChannel, requirePublished: Boolean): DecodedFrame? {
        val fileSize = ch.size()
        if (fileSize < FlogWireFormat.FRAME_HEADER_BYTES + FlogWireFormat.FRAME_TRAILER_BYTES) return null
        val winLen = minOf(fileSize, FlogWireFormat.TAIL_PROBE_BYTES.toLong()).toInt()
        val winStart = fileSize - winLen.toLong()
        val buf = FlogRecovery.readExact(ch, winStart, winLen) ?: return null
        val hasPub = buf.size >= 16 && getIntBe(buf, buf.size - 16) == FlogWireFormat.MAGIC_PUB
        if (requirePublished && !hasPub) return null
        val frameEndRel = if (hasPub) buf.size - 16 else buf.size
        val trailer = FlogFrameCodec.decodeTrailerAt(buf, frameEndRel - FlogWireFormat.FRAME_TRAILER_BYTES) ?: return null
        val frameStartRel = frameEndRel - trailer.frameLen
        if (frameStartRel < 0) return null
        val frame = (FlogFrameCodec.decodeFrame(buf, frameStartRel, winStart + frameStartRel) as? FrameDecodeResult.Ok)?.frame ?: return null
        if (hasPub) {
            val pub = FlogFrameCodec.decodePubMarker(buf, frameEndRel, frame.header.treeRevision, frame.header.headerChecksum, frame.trailer.payloadChecksum)
            if (pub !is PubDecodeResult.Valid) return null
        }
        return frame
    }

    private fun foldFromLastSummary(ch: PlatformReadChannel, treeId: TreeId, summaryOff: Long, targetEnd: Long, requirePublished: Boolean): TailProbeResult {
        val sf = FlogRecovery.readSingleFrame(ch, summaryOff) ?: return TailProbeResult.NeedFullScan
        if (sf.header.frameKind != FlogWireFormat.FRAME_KIND_TAIL_SUMMARY) return TailProbeResult.NeedFullScan
        val ts = runCatching { FlogPayloadCodec.decodeTailSummaryPayload(sf.payload) }.getOrNull() ?: return TailProbeResult.NeedFullScan
        val state = FlogTreeState(treeId, ts.summaries.firstOrNull { it.parentSessionId == null }?.sessionId ?: SessionId(treeId.value))
        ts.summaries.forEach { state.summaries[it.sessionId] = it; state.streamHeads[StreamId.forSession(it.sessionId)] = it.headSeq }
        state.treeRevision = sf.header.treeRevision
        var pos = sf.endOffset
        while (pos < targetEnd) {
            val probe = FlogRecovery.readExact(ch, pos, 4) ?: return TailProbeResult.NeedFullScan
            if (getIntBe(probe, 0) == FlogWireFormat.MAGIC_PUB) { pos += FlogWireFormat.PUB_MARKER_BYTES; continue }
            val next = FlogRecovery.readSingleFrame(ch, pos) ?: return TailProbeResult.NeedFullScan
            if (next.header.frameKind == FlogWireFormat.FRAME_KIND_COMMIT) {
                val c = runCatching { FlogPayloadCodec.decodeCommitPayload(next.payload, next.header.treeRevision) }.getOrNull() ?: return TailProbeResult.NeedFullScan
                applyCommitToTreeState(state, pos, next.header, c)
            }
            pos = next.endOffset
        }
        return if (requirePublished && pos != targetEnd) TailProbeResult.NeedFullScan
        else TailProbeResult.Summaries(state.summaries.values.toList(), state.treeRevision)
    }

    fun readEventDirect(ch: PlatformReadChannel, streamId: StreamId, loc: EventLocation): StoredEvent? {
        val raw = FlogRecovery.readExact(ch, loc.frameOffset + FlogWireFormat.FRAME_HEADER_BYTES + loc.relOffset, loc.byteLen) ?: return null
        return FlogPayloadCodec.decodeSingleEventRaw(raw, streamId, loc.treeRevision)
    }

    fun readEventColdSkipList(ch: PlatformReadChannel, streamId: StreamId, seq: Long, requirePublished: Boolean): SkipListReadResult {
        val tail = readVerifiedTailFrame(ch, requirePublished) ?: return SkipListReadResult.Fallback
        var summaryOffset = when (tail.header.frameKind) {
            FlogWireFormat.FRAME_KIND_TAIL_SUMMARY -> tail.fileOffset
            FlogWireFormat.FRAME_KIND_COMMIT -> {
                if (tail.header.isTombstone) return SkipListReadResult.Deleted
                val c = runCatching { FlogPayloadCodec.decodeCommitPayload(tail.payload, tail.header.treeRevision) }.getOrNull()
                    ?: return SkipListReadResult.Fallback
                if (c.markDeleted) return SkipListReadResult.Deleted
                c.eventDirectory.firstOrNull { it.streamId == streamId && it.seq == seq }?.let { d ->
                    val ev = readEventDirect(ch, streamId, EventLocation(tail.fileOffset, d.relOffsetInPayload, d.byteLen, tail.header.treeRevision))
                    if (ev != null) return SkipListReadResult.Found(ev)
                }
                c.lastSummaryOffset
            }
            else -> -1L
        }
        var hops = 0
        while (summaryOffset >= 0L && hops++ < 512) {
            val sf = FlogRecovery.readSingleFrame(ch, summaryOffset) ?: return SkipListReadResult.Fallback
            if (sf.header.frameKind != FlogWireFormat.FRAME_KIND_TAIL_SUMMARY) return SkipListReadResult.Fallback
            val ts = runCatching { FlogPayloadCodec.decodeTailSummaryPayload(sf.payload) }.getOrNull() ?: return SkipListReadResult.Fallback
            if (ts.summaries.any { it.deleted }) return SkipListReadResult.Deleted
            ts.windows.firstOrNull { it.streamId == streamId && seq in it.firstSeq..it.lastSeq }?.let { win ->
                return scanWindowForEvent(ch, win.firstCommitOffset, sf.fileOffset, streamId, seq)
                    ?.let { SkipListReadResult.Found(it) } ?: SkipListReadResult.Fallback
            }
            summaryOffset = ts.prevSummaryOffset
        }
        return SkipListReadResult.Fallback
    }

    private fun scanWindowForEvent(ch: PlatformReadChannel, startOff: Long, endOff: Long, streamId: StreamId, seq: Long): StoredEvent? {
        var pos = startOff
        while (pos < endOff) {
            val probe = FlogRecovery.readExact(ch, pos, 4) ?: return null
            if (getIntBe(probe, 0) == FlogWireFormat.MAGIC_PUB) { pos += FlogWireFormat.PUB_MARKER_BYTES; continue }
            val f = FlogRecovery.readSingleFrame(ch, pos) ?: return null
            if (f.header.frameKind == FlogWireFormat.FRAME_KIND_COMMIT) {
                val c = runCatching { FlogPayloadCodec.decodeCommitPayload(f.payload, f.header.treeRevision) }.getOrNull() ?: return null
                c.eventDirectory.firstOrNull { it.streamId == streamId && it.seq == seq }?.let { d ->
                    return readEventDirect(ch, streamId, EventLocation(f.fileOffset, d.relOffsetInPayload, d.byteLen, f.header.treeRevision))
                }
            }
            pos = f.endOffset
        }
        return null
    }

    fun readObjectBytes(ch: PlatformReadChannel, manifest: ObjectManifestEntry): ByteArray {
        if (manifest.totalLength == 0L) {
            if (manifest.sha256Hex != EMPTY_OBJECT_SHA256) throw StorageIoException("CORRUPT: empty object SHA-256 mismatch.")
            return ByteArray(0)
        }
        val out = ByteArray(manifest.totalLength.toInt())
        val sha = StreamingSha256(); var offset = 0
        for (slice in manifest.slices) {
            val frame = FlogRecovery.readSingleFrame(ch, slice.dataFrameOffset)
                ?: throw StorageIoException("CORRUPT: unreadable DATA slice at ${slice.dataFrameOffset}.")
            if (frame.header.frameKind != FlogWireFormat.FRAME_KIND_DATA || frame.trailer.payloadChecksum != slice.chunkCrc32c) {
                throw StorageIoException("CORRUPT: DATA slice CRC mismatch at ${slice.dataFrameOffset}.")
            }
            val chunk = FlogPayloadCodec.decodeDataPayload(frame.payload)
            if (chunk.streamId != manifest.streamId || chunk.objectId != manifest.objectId || chunk.data.size != slice.byteLen) {
                throw StorageIoException("CORRUPT: DATA slice metadata mismatch at ${slice.dataFrameOffset}.")
            }
            chunk.data.copyInto(out, destinationOffset = offset)
            sha.update(chunk.data); offset += chunk.data.size
        }
        if (offset.toLong() != manifest.totalLength || sha.digestHex() != manifest.sha256Hex) {
            throw StorageIoException("CORRUPT: object '${manifest.objectId.value}' SHA-256 mismatch.")
        }
        return out
    }
}
