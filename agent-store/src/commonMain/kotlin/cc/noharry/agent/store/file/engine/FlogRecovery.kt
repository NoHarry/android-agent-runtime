package cc.noharry.agent.store.file.engine

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.CommitPayload
import cc.noharry.agent.store.file.codec.DecodedFrame
import cc.noharry.agent.store.file.codec.FlogCodecException
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogFrameHeader
import cc.noharry.agent.store.file.codec.FlogHashing
import cc.noharry.agent.store.file.codec.FlogPayloadCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.codec.FrameDecodeResult
import cc.noharry.agent.store.file.codec.HeaderDecodeResult
import cc.noharry.agent.store.file.codec.PubDecodeResult
import cc.noharry.agent.store.file.codec.TailSummaryPayload
import cc.noharry.agent.store.file.codec.getIntBe
import cc.noharry.agent.store.file.platform.PlatformAppendChannel
import cc.noharry.agent.store.file.platform.PlatformReadChannel

internal sealed interface RecoveryResult {
    data class Ok(val state: FlogTreeState) : RecoveryResult
    data class Corrupt(val reason: String) : RecoveryResult
}

private data class ParsedStep(
    val frame: DecodedFrame,
    val commit: CommitPayload? = null,
    val tailSummary: TailSummaryPayload? = null,
)

private class ScanCursor(val treeId: TreeId, val expectedHash: ByteArray, val fileSize: Long) {
    var pos: Long = 0L
    var expectedPrevOffset: Long = -1L
    var seenGenesis: Boolean = false
    var lastCommittedRev: Long = -1L
    var lastOwnerEpoch: Long = 0L
    var lastAnyFrame: DecodedFrame? = null
    var lastCommitOrSummary: DecodedFrame? = null
    var lastCommitOrSummaryEnd: Long = 0L
    var lastPublishedPos: Long = 0L
    var sawTornTail: Boolean = false
    val state = FlogTreeState(treeId, SessionId(treeId.value))
    val pendingForReader = mutableListOf<ParsedStep>()
}

/** 4-case owner-only crash recovery and lock-free external reader scanner (`flog-storage-engine.md` §5). */
internal object FlogRecovery {
    fun recoverForOwner(
        channel: PlatformAppendChannel,
        treeId: TreeId,
        sectorAlignBarriers: Boolean,
        requirePublished: Boolean,
    ): RecoveryResult {
        val fileSize = channel.size()
        if (fileSize == 0L) return RecoveryResult.Corrupt("CORRUPT: empty .flog file for '${treeId.value}'.")
        val c = ScanCursor(treeId, FlogHashing.treeIdHash16(treeId), fileSize)
        scanForward(channel, c, ownerMode = true, requirePublished = requirePublished)?.let { return RecoveryResult.Corrupt(it) }
        if (!c.seenGenesis) return RecoveryResult.Corrupt("CORRUPT: missing valid genesis frame for '${treeId.value}'.")
        return finalizeOwnerRecovery(channel, c, sectorAlignBarriers, requirePublished)
    }

    fun scanForReader(channel: PlatformReadChannel, treeId: TreeId, requirePublished: Boolean): RecoveryResult {
        val fileSize = channel.size()
        if (fileSize == 0L) return RecoveryResult.Corrupt("CORRUPT: empty .flog file for '${treeId.value}'.")
        val c = ScanCursor(treeId, FlogHashing.treeIdHash16(treeId), fileSize)
        scanForward(channel, c, ownerMode = false, requirePublished = requirePublished)?.let { return RecoveryResult.Corrupt(it) }
        if (requirePublished) {
            if (c.lastPublishedPos == 0L) return RecoveryResult.Corrupt("NO_PUBLISHED_FRAME: '${treeId.value}'.")
            c.state.lastValidEndOffset = c.lastPublishedPos
            c.state.lastPublishedEndOffset = c.lastPublishedPos
            c.state.durableRevision = c.state.visibleRevision
        } else if (!c.seenGenesis) {
            return RecoveryResult.Corrupt("CORRUPT: missing valid genesis frame for '${treeId.value}'.")
        }
        return RecoveryResult.Ok(c.state)
    }

    private fun scanForward(ch: PlatformReadChannel, c: ScanCursor, ownerMode: Boolean, requirePublished: Boolean): String? {
        while (c.pos < c.fileSize) {
            val last = c.lastAnyFrame
            if (last != null && last.endOffset == c.pos && last.header.frameKind != FlogWireFormat.FRAME_KIND_DATA) {
                when (val act = handlePubAt(ch, c, last, ownerMode, requirePublished)) {
                    StepAction.CONTINUE -> continue
                    StepAction.STOP_TORN -> break
                    is StepAction.Error -> return act.reason
                    StepAction.PROCEED -> Unit
                }
            }
            when (val act = handleFrameAt(ch, c, ownerMode, requirePublished)) {
                StepAction.STOP_TORN -> break
                is StepAction.Error -> return act.reason
                StepAction.CONTINUE, StepAction.PROCEED -> Unit
            }
        }
        return null
    }

    private fun handlePubAt(
        ch: PlatformReadChannel,
        c: ScanCursor,
        last: DecodedFrame,
        ownerMode: Boolean,
        requirePublished: Boolean,
    ): StepAction {
        val bytes = readUpTo(ch, c.pos, FlogWireFormat.PUB_MARKER_BYTES)
        val res = FlogFrameCodec.decodePubMarker(bytes, 0, last.header.treeRevision, last.header.headerChecksum, last.trailer.payloadChecksum)
        return when (res) {
            is PubDecodeResult.Valid -> {
                c.pos += FlogWireFormat.PUB_MARKER_BYTES
                c.lastPublishedPos = c.pos
                if (!ownerMode && requirePublished) { c.pendingForReader.forEach { applyStep(c.state, it) }; c.pendingForReader.clear() }
                c.state.durableRevision = last.header.treeRevision
                c.state.lastPublishedEndOffset = c.lastPublishedPos
                StepAction.CONTINUE
            }
            PubDecodeResult.NotPub -> StepAction.PROCEED
            PubDecodeResult.Incomplete -> { c.sawTornTail = true; StepAction.STOP_TORN }
            is PubDecodeResult.InvalidBinding ->
                if (c.pos + FlogWireFormat.PUB_MARKER_BYTES == c.fileSize) { c.sawTornTail = true; StepAction.STOP_TORN }
                else StepAction.Error("CORRUPT: mid-file invalid PUB! at offset ${c.pos}: ${res.reason}")
        }
    }

    private fun handleFrameAt(ch: PlatformReadChannel, c: ScanCursor, ownerMode: Boolean, requirePublished: Boolean): StepAction {
        val headerBytes = readUpTo(ch, c.pos, FlogWireFormat.FRAME_HEADER_BYTES)
        val header = when (val h = FlogFrameCodec.decodeHeader(headerBytes)) {
            is HeaderDecodeResult.Ok -> h.header
            HeaderDecodeResult.Incomplete -> { c.sawTornTail = true; return StepAction.STOP_TORN }
            is HeaderDecodeResult.UnsupportedFormat -> return StepAction.Error("UNSUPPORTED_VERSION: ${h.reason}")
            HeaderDecodeResult.BadMagic, is HeaderDecodeResult.BadChecksum -> {
                val hasLater = scanForLaterFrameMarker(ch, c.pos + FlogWireFormat.FRAME_HEADER_BYTES, c.fileSize)
                return if (!hasLater && c.pos >= c.lastPublishedPos) { c.sawTornTail = true; StepAction.STOP_TORN }
                else StepAction.Error("CORRUPT: bad frame header at offset ${c.pos}.")
            }
        }
        validateChain(c, header)?.let { return StepAction.Error(it) }
        if (c.pos + header.frameLen.toLong() > c.fileSize) { c.sawTornTail = true; return StepAction.STOP_TORN }
        val full = readExact(ch, c.pos, header.frameLen) ?: run { c.sawTornTail = true; return StepAction.STOP_TORN }
        return processDecodedFrame(c, header.frameLen.toLong(), FlogFrameCodec.decodeFrame(full, 0, c.pos), ownerMode, requirePublished)
    }

    private fun validateChain(c: ScanCursor, h: FlogFrameHeader): String? {
        if (!h.treeIdHash.contentEquals(c.expectedHash)) return "CHAIN_BROKEN: treeIdHash mismatch at ${c.pos}."
        if (h.prevFrameOffset != c.expectedPrevOffset) return "CHAIN_BROKEN: prevFrameOffset=${h.prevFrameOffset} != ${c.expectedPrevOffset}."
        return when (h.frameKind) {
            FlogWireFormat.FRAME_KIND_COMMIT -> when {
                !c.seenGenesis && h.treeRevision != 0L -> "CHAIN_BROKEN: genesis revision=${h.treeRevision} != 0."
                c.seenGenesis && h.treeRevision != c.lastCommittedRev + 1L -> "CHAIN_BROKEN: revision=${h.treeRevision} != ${c.lastCommittedRev + 1L}."
                c.seenGenesis && h.ownerEpoch < c.lastOwnerEpoch -> "CHAIN_BROKEN: ownerEpoch regressed ${h.ownerEpoch} < ${c.lastOwnerEpoch}."
                else -> null
            }
            FlogWireFormat.FRAME_KIND_DATA, FlogWireFormat.FRAME_KIND_TAIL_SUMMARY -> when {
                !c.seenGenesis -> "CHAIN_BROKEN: non-COMMIT frame before genesis at ${c.pos}."
                h.treeRevision != c.lastCommittedRev -> "CHAIN_BROKEN: rev=${h.treeRevision} != ${c.lastCommittedRev}."
                else -> null
            }
            else -> "UNSUPPORTED_VERSION: unknown frameKind=${h.frameKind}."
        }
    }

    private fun processDecodedFrame(
        c: ScanCursor,
        expectedLen: Long,
        decoded: FrameDecodeResult,
        ownerMode: Boolean,
        requirePublished: Boolean,
    ): StepAction = when (decoded) {
        is FrameDecodeResult.Incomplete -> { c.sawTornTail = true; StepAction.STOP_TORN }
        is FrameDecodeResult.UnsupportedFormat -> StepAction.Error("UNSUPPORTED_VERSION: ${decoded.reason}")
        is FrameDecodeResult.Corrupt -> {
            val tornTrailerAtEof = decoded.reason.startsWith("Missing trailer") && c.pos + expectedLen == c.fileSize
            if (tornTrailerAtEof && c.pos >= c.lastPublishedPos) { c.sawTornTail = true; StepAction.STOP_TORN }
            else StepAction.Error("CORRUPT: at offset ${c.pos}: ${decoded.reason}")
        }
        is FrameDecodeResult.Ok -> acceptValidFrame(c, decoded.frame, ownerMode, requirePublished)
    }

    private fun acceptValidFrame(c: ScanCursor, frame: DecodedFrame, ownerMode: Boolean, requirePublished: Boolean): StepAction {
        val step = try {
            decodeStepPayload(c, frame)
        } catch (e: FlogCodecException) {
            return StepAction.Error("CORRUPT: payload decode failed at ${frame.fileOffset}: ${e.message}")
        } ?: return StepAction.Error("CHAIN_BROKEN: invalid payload semantics at ${frame.fileOffset}.")

        c.expectedPrevOffset = frame.fileOffset
        c.lastAnyFrame = frame
        c.pos = frame.endOffset
        if (frame.header.frameKind != FlogWireFormat.FRAME_KIND_DATA) {
            c.lastCommitOrSummary = frame
            c.lastCommitOrSummaryEnd = frame.endOffset
            if (frame.header.frameKind == FlogWireFormat.FRAME_KIND_COMMIT) {
                c.seenGenesis = true
                c.lastCommittedRev = frame.header.treeRevision
                if (frame.header.ownerEpoch > c.lastOwnerEpoch) c.lastOwnerEpoch = frame.header.ownerEpoch
            }
        }
        if (ownerMode || !requirePublished) applyStep(c.state, step) else c.pendingForReader += step
        return StepAction.CONTINUE
    }

    private fun decodeStepPayload(c: ScanCursor, frame: DecodedFrame): ParsedStep? = when (frame.header.frameKind) {
        FlogWireFormat.FRAME_KIND_DATA -> { FlogPayloadCodec.decodeDataPayload(frame.payload); ParsedStep(frame) }
        FlogWireFormat.FRAME_KIND_COMMIT -> {
            val commit = FlogPayloadCodec.decodeCommitPayload(frame.payload, frame.header.treeRevision)
            if (!c.seenGenesis && commit.authorityKind != FlogWireFormat.AUTHORITY_SYSTEM_CREATE) return null
            if (commit.objectManifests.any { m -> m.slices.any { it.dataFrameOffset < 0L || it.dataFrameOffset >= frame.fileOffset } }) return null
            ParsedStep(frame, commit = commit)
        }
        FlogWireFormat.FRAME_KIND_TAIL_SUMMARY -> ParsedStep(frame, tailSummary = FlogPayloadCodec.decodeTailSummaryPayload(frame.payload))
        else -> null
    }

    private fun applyStep(state: FlogTreeState, step: ParsedStep) {
        when {
            step.commit != null -> applyCommitToTreeState(state, step.frame.fileOffset, step.frame.header, step.commit)
            step.tailSummary != null -> {
                state.lastFrameOffset = step.frame.fileOffset
                state.lastSummaryOffset = step.frame.fileOffset
                state.lastValidEndOffset = step.frame.endOffset
                state.commitsSinceSummary = 0
                state.windowsSinceSummary.clear()
            }
            else -> { state.lastFrameOffset = step.frame.fileOffset; state.lastValidEndOffset = step.frame.endOffset }
        }
    }

    private fun finalizeOwnerRecovery(
        ch: PlatformAppendChannel,
        c: ScanCursor,
        sectorAlignBarriers: Boolean,
        requirePublished: Boolean,
    ): RecoveryResult {
        val lastGood = c.lastCommitOrSummary ?: return RecoveryResult.Corrupt("CORRUPT: no valid commit frame.")
        val keepEnd = if (c.lastPublishedPos == c.lastCommitOrSummaryEnd + FlogWireFormat.PUB_MARKER_BYTES) c.lastPublishedPos
        else c.lastCommitOrSummaryEnd
        if (c.sawTornTail || keepEnd < c.fileSize) {
            ch.truncate(keepEnd)
            ch.force(true)
            c.state.lastFrameOffset = lastGood.fileOffset
            c.state.lastValidEndOffset = c.lastCommitOrSummaryEnd
        }
        if (requirePublished && c.lastPublishedPos < c.lastCommitOrSummaryEnd) {
            promoteUnpublishedTail(ch, c.state, lastGood, sectorAlignBarriers)
        } else {
            c.state.lastPublishedEndOffset = keepEnd
            c.state.durableRevision = c.state.treeRevision
        }
        return RecoveryResult.Ok(c.state)
    }

    private fun promoteUnpublishedTail(ch: PlatformAppendChannel, state: FlogTreeState, lastGood: DecodedFrame, align: Boolean) {
        val endOff = lastGood.endOffset
        if (align && (endOff % FlogWireFormat.SECTOR_ALIGN_BYTES.toLong()) != 0L) {
            val payload = FlogPayloadCodec.encodeTailSummaryPayload(
                TailSummaryPayload(
                    state.summaries.values.maxOfOrNull { it.updatedAtEpochMillis } ?: 0L,
                    state.lastCommitFrameOffset, state.lastSummaryOffset, state.pendingWorkCount(),
                    state.summaries.values.toList(), state.snapshotTailWindows(),
                ),
            )
            var flags = FlogWireFormat.FLAG_BARRIER
            if (state.treeId == TreeId.HOST) flags = flags or FlogWireFormat.FLAG_HOST_STREAM
            val encoded = FlogFrameCodec.encodeFrame(
                FlogWireFormat.FRAME_KIND_TAIL_SUMMARY, flags, FlogHashing.treeIdHash16(state.treeId),
                state.treeRevision, state.ownerEpoch, lastGood.fileOffset, payload, endOff, alignToSector = true,
            )
            val tsOff = ch.appendAll(encoded.bytes)
            ch.force(true)
            val pub = FlogFrameCodec.encodePubMarker(encoded.header.treeRevision, encoded.header.headerChecksum, encoded.payloadChecksum)
            val pubOff = ch.appendAll(pub)
            state.lastFrameOffset = tsOff; state.lastSummaryOffset = tsOff
            state.lastValidEndOffset = tsOff + encoded.bytes.size.toLong()
            state.lastPublishedEndOffset = pubOff + pub.size.toLong()
            state.commitsSinceSummary = 0; state.windowsSinceSummary.clear()
        } else {
            ch.force(true)
            val pub = FlogFrameCodec.encodePubMarker(lastGood.header.treeRevision, lastGood.header.headerChecksum, lastGood.trailer.payloadChecksum)
            state.lastPublishedEndOffset = ch.appendAll(pub) + pub.size.toLong()
        }
        state.durableRevision = state.treeRevision
    }

    private fun scanForLaterFrameMarker(ch: PlatformReadChannel, start: Long, fileSize: Long): Boolean {
        var pos = start
        while (pos < fileSize) {
            val len = minOf(fileSize - pos, 65_536L).toInt()
            val buf = readExact(ch, pos, len) ?: return false
            for (i in 0..(buf.size - 4)) {
                val w = getIntBe(buf, i)
                if (w == FlogWireFormat.MAGIC_GOLF || w == FlogWireFormat.MAGIC_PUB) return true
            }
            if (pos + len >= fileSize) break
            pos += (len - 3).coerceAtLeast(1)
        }
        return false
    }

    internal fun readSingleFrame(ch: PlatformReadChannel, offset: Long): DecodedFrame? {
        val hdrBytes = readExact(ch, offset, FlogWireFormat.FRAME_HEADER_BYTES) ?: return null
        val hdr = (FlogFrameCodec.decodeHeader(hdrBytes) as? HeaderDecodeResult.Ok)?.header ?: return null
        val raw = readExact(ch, offset, hdr.frameLen) ?: return null
        return (FlogFrameCodec.decodeFrame(raw, 0, offset) as? FrameDecodeResult.Ok)?.frame
    }

    internal fun readExact(ch: PlatformReadChannel, offset: Long, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = ch.pread(offset + got, out, got, length - got)
            if (n <= 0) return null
            got += n
        }
        return out
    }

    private fun readUpTo(ch: PlatformReadChannel, offset: Long, maxLen: Int): ByteArray {
        val out = ByteArray(maxLen)
        var got = 0
        while (got < maxLen) {
            val n = ch.pread(offset + got, out, got, maxLen - got)
            if (n <= 0) break
            got += n
        }
        return if (got == maxLen) out else out.copyOf(got)
    }

    private sealed interface StepAction {
        data object CONTINUE : StepAction
        data object PROCEED : StepAction
        data object STOP_TORN : StepAction
        data class Error(val reason: String) : StepAction
    }
}
