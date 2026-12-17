package cc.noharry.agent.store.file.codec

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import okio.Buffer

/** Big-endian binary encoder/decoder for `DATA`, `COMMIT`, and `TAIL_SUMMARY` payloads. */
internal object FlogPayloadCodec {
    private const val BIT_SESSION_ID = 1 shl 0
    private const val BIT_ALIAS = 1 shl 1
    private const val BIT_WORKSPACE_ID = 1 shl 2
    private const val BIT_TITLE = 1 shl 3
    private const val BIT_TITLE_USER_SET = 1 shl 4
    private const val BIT_CLEAR_TITLE = 1 shl 5
    private const val BIT_PINNED = 1 shl 6
    private const val BIT_UPDATED_AT = 1 shl 7
    private const val BIT_DELETED = 1 shl 8

    fun encodeDataPayload(payload: DataChunkPayload): ByteArray {
        require(payload.data.size in 1..FlogWireFormat.MAX_DATA_CHUNK_BYTES) { "DATA slice size out of range: ${payload.data.size}." }
        require(payload.logicalChunkIndex >= 0 && payload.sliceIndex in 0..0xFFFF) { "Invalid chunk/slice index." }
        return Buffer().apply {
            writeStr16(payload.streamId.value)
            writeStr16(payload.objectId.value)
            writeInt(payload.logicalChunkIndex)
            writeShort(payload.sliceIndex)
            writeInt(payload.data.size)
            write(payload.data)
        }.readByteArray()
    }

    fun decodeDataPayload(bytes: ByteArray): DataChunkPayload = runDecode {
        val buf = Buffer().write(bytes)
        val sid = StreamId(buf.readReqStr16("streamId"))
        val oid = ObjectId(buf.readReqStr16("objectId"))
        val logicalIdx = buf.readI32("logicalChunkIndex")
        val sliceIdx = buf.readU16()
        val len = buf.readI32("chunkByteLen")
        if (logicalIdx < 0 || len !in 1..FlogWireFormat.MAX_DATA_CHUNK_BYTES || buf.size != len.toLong()) {
            throw FlogCodecException("Invalid DATA payload bounds: idx=$logicalIdx len=$len rem=${buf.size}.")
        }
        DataChunkPayload(sid, oid, logicalIdx, sliceIdx, buf.readByteArray(len.toLong()))
    }

    fun encodeCommitPayload(payload: CommitPayload): EncodedCommitPayload {
        val streams = linkedSetOf<StreamId>().apply {
            payload.heads.forEach { add(it.streamId) }
            payload.events.forEach { add(it.streamId) }
            payload.objectManifests.forEach { add(it.streamId) }
        }.toList()
        val idx = streams.withIndex().associate { it.value to it.index }
        val buf = Buffer()
        buf.writeLong(payload.committedAtEpochMillis)
        buf.writeLong(payload.lastSummaryOffset)
        buf.writeStr16(payload.operationId.value)
        buf.writeStr16(payload.inputDigest)
        buf.writeByte(payload.authorityKind.toInt())
        buf.writeU16(streams.size); streams.forEach { buf.writeStr16(it.value) }
        buf.writeU16(payload.heads.size)
        payload.heads.forEach { h -> buf.writeU16(idx.getValue(h.streamId)); buf.writeLong(h.expectedSeq); buf.writeLong(h.newHeadSeq) }
        buf.writeInt(payload.events.size)
        val rawEvents = payload.events.map { encodeEvent(it, idx.getValue(it.streamId)) }
        var rel = buf.size.toInt() + payload.events.size * FlogWireFormat.EVENT_DIR_ENTRY_BYTES
        val dir = ArrayList<EventDirectoryEntry>(payload.events.size)
        payload.events.forEachIndexed { i, ev ->
            val raw = rawEvents[i]
            dir += EventDirectoryEntry(ev.streamId, ev.seq, rel, raw.size)
            buf.writeU16(idx.getValue(ev.streamId)); buf.writeShort(0); buf.writeLong(ev.seq); buf.writeInt(rel); buf.writeInt(raw.size)
            rel += raw.size
        }
        rawEvents.forEach { buf.write(it) }
        writeObjectManifests(buf, payload.objectManifests, idx)
        writeWorkChanges(buf, payload.workChanges)
        writeCommitSummary(buf, payload.summaryPatch, payload.markDeleted)
        return EncodedCommitPayload(buf.readByteArray(), dir)
    }

    fun decodeCommitPayload(bytes: ByteArray, treeRevision: Long): CommitPayload = runDecode {
        val buf = Buffer().write(bytes)
        val committedAt = buf.readI64("committedAt")
        val lastSummary = buf.readI64("lastSummaryOffset")
        val opId = OperationId(buf.readReqStr16("operationId"))
        val digest = buf.readReqStr16("inputDigest")
        val authority = buf.readU8("authorityKind").toByte()
        val streams = List(buf.readU16()) { StreamId(buf.readReqStr16("streamTable")) }
        val heads = List(buf.readU16()) {
            CommitHeadEntry(streamAt(streams, buf.readU16()), buf.readI64("expectedSeq"), buf.readI64("newHeadSeq"))
        }
        val eventCount = buf.readI32("eventCount")
        if (eventCount < 0) throw FlogCodecException("Negative eventCount=$eventCount.")
        val dir = List(eventCount) {
            val sid = streamAt(streams, buf.readU16()); buf.readU16()
            EventDirectoryEntry(sid, buf.readI64("dirSeq"), buf.readI32("relOff"), buf.readI32("byteLen"))
        }
        val events = List(eventCount) { decodeEvent(buf, streams, treeRevision) }
        val manifests = readObjectManifests(buf, streams)
        val work = readWorkChanges(buf)
        val (patch, deleted) = readCommitSummary(buf)
        if (!buf.exhausted()) throw FlogCodecException("Trailing ${buf.size} bytes in COMMIT payload.")
        CommitPayload(committedAt, lastSummary, opId, digest, authority, heads, events, dir, manifests, work, patch, deleted)
    }

    /** Decodes one event directly from bytes read at `frameOffset + 64 + relOffsetInPayload` (O(1) seek). */
    fun decodeSingleEventRaw(eventBytes: ByteArray, streamId: StreamId, treeRevision: Long): StoredEvent = runDecode {
        val buf = Buffer().write(eventBytes)
        buf.readU16() // streamIdx
        val ev = StoredEvent(
            streamId = streamId,
            seq = buf.readI64("seq"),
            treeRevision = treeRevision,
            recordedAtEpochMillis = buf.readI64("recordedAt"),
            turnId = buf.readOptStr16()?.let(::TurnId),
            spanId = buf.readOptStr16(),
            type = buf.readReqStr16("eventType"),
            payloadJson = buf.readStr32(),
        )
        if (!buf.exhausted()) throw FlogCodecException("Trailing ${buf.size} bytes in single event slice.")
        ev
    }

    fun encodeTailSummaryPayload(payload: TailSummaryPayload): ByteArray = Buffer().apply {
        writeLong(payload.writtenAtEpochMillis)
        writeLong(payload.lastCommitFrameOffset)
        writeLong(payload.prevSummaryOffset)
        writeInt(payload.pendingWorkCount)
        writeU16(payload.summaries.size); payload.summaries.forEach { writeSessionSummary(this, it) }
        writeU16(payload.windows.size)
        payload.windows.forEach { w -> writeStr16(w.streamId.value); writeLong(w.firstSeq); writeLong(w.lastSeq); writeLong(w.firstCommitOffset) }
    }.readByteArray()

    fun decodeTailSummaryPayload(bytes: ByteArray): TailSummaryPayload = runDecode {
        val buf = Buffer().write(bytes)
        val writtenAt = buf.readI64("writtenAt")
        val lastCommit = buf.readI64("lastCommitFrameOffset")
        val prevSummary = buf.readI64("prevSummaryOffset")
        val pendingWork = buf.readI32("pendingWorkCount")
        if (pendingWork < 0) throw FlogCodecException("Negative pendingWorkCount=$pendingWork.")
        val summaries = List(buf.readU16()) { readSessionSummary(buf) }
        val windows = List(buf.readU16()) {
            TailSummaryWindow(StreamId(buf.readReqStr16("winStream")), buf.readI64("firstSeq"), buf.readI64("lastSeq"), buf.readI64("firstOff"))
        }
        if (!buf.exhausted()) throw FlogCodecException("Trailing ${buf.size} bytes in TAIL_SUMMARY payload.")
        TailSummaryPayload(writtenAt, lastCommit, prevSummary, pendingWork, summaries, windows)
    }

    private fun encodeEvent(e: StoredEvent, streamIdx: Int): ByteArray = Buffer().apply {
        writeU16(streamIdx); writeLong(e.seq); writeLong(e.recordedAtEpochMillis)
        writeStr16(e.turnId?.value.orEmpty()); writeStr16(e.spanId.orEmpty())
        writeStr16(e.type); writeStr32(e.payloadJson)
    }.readByteArray()

    private fun decodeEvent(buf: Buffer, streams: List<StreamId>, rev: Long): StoredEvent = StoredEvent(
        streamId = streamAt(streams, buf.readU16()),
        seq = buf.readI64("seq"),
        treeRevision = rev,
        recordedAtEpochMillis = buf.readI64("recordedAt"),
        turnId = buf.readOptStr16()?.let(::TurnId),
        spanId = buf.readOptStr16(),
        type = buf.readReqStr16("eventType"),
        payloadJson = buf.readStr32(),
    )

    private fun writeObjectManifests(buf: Buffer, manifests: List<ObjectManifestEntry>, idx: Map<StreamId, Int>) {
        buf.writeU16(manifests.size)
        manifests.forEach { m ->
            buf.writeU16(idx.getValue(m.streamId)); buf.writeStr16(m.objectId.value); buf.writeStr16(m.mediaType)
            buf.writeLong(m.totalLength); buf.write(FlogHashing.hexToBytes32(m.sha256Hex))
            buf.writeU16(m.slices.size)
            m.slices.forEach { s -> buf.writeLong(s.dataFrameOffset); buf.writeInt(s.byteLen); buf.writeInt(s.chunkCrc32c) }
        }
    }

    private fun readObjectManifests(buf: Buffer, streams: List<StreamId>): List<ObjectManifestEntry> = List(buf.readU16()) {
        val sid = streamAt(streams, buf.readU16())
        val oid = ObjectId(buf.readReqStr16("objectId"))
        val media = buf.readReqStr16("mediaType")
        val len = buf.readI64("totalLength")
        if (len !in 0L..FlogWireFormat.MAX_OBJECT_BYTES) throw FlogCodecException("Invalid object length=$len.")
        if (buf.size < 32L) throw FlogCodecException("Truncated sha256.")
        val sha = FlogHashing.bytesToHex(buf.readByteArray(32L))
        val slices = List(buf.readU16()) { ObjectSliceLocator(buf.readI64("off"), buf.readI32("len"), buf.readI32("crc")) }
        ObjectManifestEntry(sid, oid, media, len, sha, slices)
    }

    private fun writeWorkChanges(buf: Buffer, changes: List<WorkChange>) {
        buf.writeU16(changes.size)
        changes.forEach { c ->
            val kind = when (c) {
                is WorkChange.Enqueue -> 1; is WorkChange.Claim -> 2; is WorkChange.Consume -> 3
                is WorkChange.Complete -> 4; is WorkChange.Cancel -> 5
            }
            buf.writeByte(kind); buf.writeStr16(c.deliveryId.value); buf.writeLong(c.recordedAtEpochMillis)
            when (c) {
                is WorkChange.Enqueue -> { buf.writeStr16(c.targetStreamId.value); buf.writeStr16(c.kind); buf.writeStr32(c.payloadJson) }
                is WorkChange.Claim -> { buf.writeStr16(c.claimToken); buf.writeStr16(c.claimedBy) }
                is WorkChange.Consume -> buf.writeNullableStr16(c.claimToken)
                is WorkChange.Complete -> buf.writeNullableStr16(c.claimToken)
                is WorkChange.Cancel -> buf.writeNullableStr16(c.reason)
            }
        }
    }

    private fun readWorkChanges(buf: Buffer): List<WorkChange> = List(buf.readU16()) {
        val kind = buf.readU8("workKind")
        val id = DeliveryId(buf.readReqStr16("deliveryId"))
        val at = buf.readI64("recordedAt")
        when (kind) {
            1 -> WorkChange.Enqueue(id, StreamId(buf.readReqStr16("target")), buf.readReqStr16("kind"), buf.readStr32(), at)
            2 -> WorkChange.Claim(id, buf.readReqStr16("claimToken"), buf.readReqStr16("claimedBy"), at)
            3 -> WorkChange.Consume(id, buf.readNullableStr16(), at)
            4 -> WorkChange.Complete(id, buf.readNullableStr16(), at)
            5 -> WorkChange.Cancel(id, buf.readNullableStr16(), at)
            else -> throw FlogCodecException("Unknown workChange kind=$kind.")
        }
    }

    private fun writeCommitSummary(buf: Buffer, patch: SummaryPatch?, markDeleted: Boolean) {
        if (patch == null && !markDeleted) { buf.writeByte(0); return }
        buf.writeByte(1)
        writeSummaryPatch(buf, patch ?: SummaryPatch(), markDeleted, depth = 0)
    }

    private fun readCommitSummary(buf: Buffer): Pair<SummaryPatch?, Boolean> = when (val p = buf.readU8("summaryPresent")) {
        0 -> null to false
        1 -> readSummaryPatch(buf, depth = 0)
        else -> throw FlogCodecException("Invalid summaryPatchPresent=$p.")
    }

    private fun writeSummaryPatch(buf: Buffer, p: SummaryPatch, markDeleted: Boolean, depth: Int) {
        require(depth <= FlogWireFormat.MAX_SUMMARY_PATCH_DEPTH) { "SummaryPatch depth exceeded." }
        var mask = 0
        if (p.sessionId != null) mask = mask or BIT_SESSION_ID
        if (p.alias != null) mask = mask or BIT_ALIAS
        if (p.workspaceId != null) mask = mask or BIT_WORKSPACE_ID
        if (p.title != null) mask = mask or BIT_TITLE
        if (p.titleIsUserSet) mask = mask or BIT_TITLE_USER_SET
        if (p.clearTitle) mask = mask or BIT_CLEAR_TITLE
        if (p.pinned != null) mask = mask or BIT_PINNED
        if (p.updatedAtEpochMillis != null) mask = mask or BIT_UPDATED_AT
        if (markDeleted) mask = mask or BIT_DELETED
        buf.writeShort(mask)
        p.sessionId?.let { buf.writeStr16(it.value) }
        p.alias?.let { buf.writeStr16(it) }
        p.workspaceId?.let { buf.writeStr16(it) }
        p.title?.let { buf.writeStr16(it) }
        p.pinned?.let { buf.writeByte(if (it) 1 else 0) }
        p.updatedAtEpochMillis?.let { buf.writeLong(it) }
        buf.writeU16(p.createdSessions.size); p.createdSessions.forEach { writeNewSessionSummary(buf, it) }
        buf.writeU16(p.additionalPatches.size); p.additionalPatches.forEach { writeSummaryPatch(buf, it, false, depth + 1) }
    }

    private fun readSummaryPatch(buf: Buffer, depth: Int): Pair<SummaryPatch?, Boolean> {
        if (depth > FlogWireFormat.MAX_SUMMARY_PATCH_DEPTH) throw FlogCodecException("SummaryPatch nesting exceeds max.")
        val mask = buf.readU16()
        val sid = if ((mask and BIT_SESSION_ID) != 0) SessionId(buf.readReqStr16("sessionId")) else null
        val alias = if ((mask and BIT_ALIAS) != 0) buf.readStr16() else null
        val ws = if ((mask and BIT_WORKSPACE_ID) != 0) buf.readStr16() else null
        val title = if ((mask and BIT_TITLE) != 0) buf.readStr16() else null
        val pinned = if ((mask and BIT_PINNED) != 0) buf.readBoolByte() else null
        val updatedAt = if ((mask and BIT_UPDATED_AT) != 0) buf.readI64("updatedAt") else null
        val created = List(buf.readU16()) { readNewSessionSummary(buf) }
        val extra = List(buf.readU16()) { readSummaryPatch(buf, depth + 1).first ?: SummaryPatch() }
        val deleted = (mask and BIT_DELETED) != 0
        val hasFields = (mask and BIT_DELETED.inv()) != 0 || created.isNotEmpty() || extra.isNotEmpty()
        val patch = if (hasFields || !deleted) {
            SummaryPatch(sid, alias, ws, title, (mask and BIT_TITLE_USER_SET) != 0, (mask and BIT_CLEAR_TITLE) != 0, pinned, updatedAt, created, extra)
        } else null
        return patch to deleted
    }

    private fun writeNewSessionSummary(buf: Buffer, s: NewSessionSummary) {
        buf.writeStr16(s.sessionId.value); buf.writeNullableStr16(s.parentSessionId?.value)
        buf.writeNullableStr16(s.alias); buf.writeNullableStr16(s.workspaceId); buf.writeNullableStr16(s.title)
        buf.writeByte((if (s.userTitleSet) 1 else 0) or (if (s.pinned) 2 else 0)); buf.writeLong(s.createdAtEpochMillis)
    }

    private fun readNewSessionSummary(buf: Buffer): NewSessionSummary {
        val sid = SessionId(buf.readReqStr16("newSessionId"))
        val parent = buf.readNullableStr16()?.let(::SessionId)
        val alias = buf.readNullableStr16(); val ws = buf.readNullableStr16(); val title = buf.readNullableStr16()
        val bits = buf.readU8("newSummaryBits")
        return NewSessionSummary(sid, parent, alias, ws, title, (bits and 1) != 0, (bits and 2) != 0, buf.readI64("createdAt"))
    }

    private fun writeSessionSummary(buf: Buffer, s: SessionSummaryRecord) {
        buf.writeStr16(s.sessionId.value); buf.writeStr16(s.treeId.value)
        buf.writeNullableStr16(s.parentSessionId?.value); buf.writeNullableStr16(s.alias)
        buf.writeNullableStr16(s.workspaceId); buf.writeNullableStr16(s.title)
        buf.writeByte((if (s.userTitleSet) 1 else 0) or (if (s.pinned) 2 else 0) or (if (s.deleted) 4 else 0))
        buf.writeLong(s.headSeq); buf.writeLong(s.treeRevision); buf.writeLong(s.createdAtEpochMillis); buf.writeLong(s.updatedAtEpochMillis)
    }

    private fun readSessionSummary(buf: Buffer): SessionSummaryRecord {
        val sid = SessionId(buf.readReqStr16("summarySessionId")); val tid = TreeId(buf.readReqStr16("summaryTreeId"))
        val parent = buf.readNullableStr16()?.let(::SessionId); val alias = buf.readNullableStr16()
        val ws = buf.readNullableStr16(); val title = buf.readNullableStr16(); val bits = buf.readU8("summaryBits")
        return SessionSummaryRecord(
            sid, tid, parent, alias, ws, title, (bits and 1) != 0, (bits and 2) != 0,
            buf.readI64("headSeq"), buf.readI64("treeRevision"), buf.readI64("createdAt"), buf.readI64("updatedAt"), (bits and 4) != 0,
        )
    }

    private fun streamAt(table: List<StreamId>, i: Int): StreamId =
        table.getOrNull(i) ?: throw FlogCodecException("Stream index $i out of range ${table.size}.")

    private inline fun <T> runDecode(block: () -> T): T = try { block() } catch (e: FlogCodecException) { throw e } catch (e: Throwable) {
        throw FlogCodecException("Malformed .flog payload: ${e.message}", e)
    }

    private fun Buffer.req(n: Long, name: String) { if (size < n) throw FlogCodecException("Truncated $name.") }
    private fun Buffer.writeU16(v: Int) { require(v in 0..0xFFFF) { "Out of u16: $v" }; writeShort(v) }
    private fun Buffer.writeStr16(s: String) { val b = s.encodeToByteArray(); writeU16(b.size); write(b) }
    private fun Buffer.writeNullableStr16(s: String?) { if (s == null) writeByte(0) else { writeByte(1); writeStr16(s) } }
    private fun Buffer.writeStr32(s: String) { val b = s.encodeToByteArray(); writeInt(b.size); write(b) }
    private fun Buffer.readU8(f: String): Int { req(1L, f); return readByte().toInt() and 0xFF }
    private fun Buffer.readBoolByte(): Boolean = when (val b = readU8("bool")) { 0 -> false; 1 -> true; else -> throw FlogCodecException("Bad bool $b.") }
    private fun Buffer.readU16(): Int { req(2L, "u16"); return readShort().toInt() and 0xFFFF }
    private fun Buffer.readI32(f: String): Int { req(4L, f); return readInt() }
    private fun Buffer.readI64(f: String): Long { req(8L, f); return readLong() }
    private fun Buffer.readStr16(): String { val n = readU16().toLong(); req(n, "str16"); return readUtf8(n) }
    private fun Buffer.readReqStr16(f: String): String = readStr16().takeIf { it.isNotEmpty() } ?: throw FlogCodecException("Blank $f.")
    private fun Buffer.readOptStr16(): String? = readStr16().takeIf { it.isNotEmpty() }
    private fun Buffer.readNullableStr16(): String? = when (val t = readU8("nullable")) { 0 -> null; 1 -> readStr16(); else -> throw FlogCodecException("Bad tag $t.") }
    private fun Buffer.readStr32(): String { val n = readI32("str32Len").toLong(); if (n < 0) throw FlogCodecException("Neg str32"); req(n, "str32"); return readUtf8(n) }
}
