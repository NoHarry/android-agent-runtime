package cc.noharry.agent.store.file.engine

import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.PendingObject
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.DataChunkPayload
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogHashing
import cc.noharry.agent.store.file.codec.FlogPayloadCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.codec.ObjectManifestEntry
import cc.noharry.agent.store.file.codec.ObjectSliceLocator
import cc.noharry.agent.store.file.codec.StreamingSha256
import cc.noharry.agent.store.file.codec.TailSummaryPayload
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.PlatformAppendChannel

/** Inline `DATA` chunk slicing, staged object SHA-256 verification, and `TAIL_SUMMARY` emission helpers. */
internal object FlogObjectStager {
    fun validateAndBuildManifests(
        ch: PlatformAppendChannel,
        treeIdHash: ByteArray,
        state: FlogTreeState,
        objects: List<PendingObject>,
        config: FlogConfig,
    ): EnginePlan<List<ObjectManifestEntry>> {
        if (objects.isEmpty()) return EnginePlan.Ok(emptyList())
        val seen = hashSetOf<FlogObjectKey>()
        val prepared = ArrayList<Triple<PendingObject, List<ObjectSliceLocator>, String>>(objects.size)
        for (obj in objects) {
            val key = FlogObjectKey(obj.streamId, obj.objectId)
            if (!seen.add(key)) return EnginePlan.Conflict("Duplicate object '${obj.objectId.value}'.")
            if (key in state.publishedObjects) return EnginePlan.Conflict("Object '${obj.objectId.value}' is already published.")
            val resolved = when (obj) {
                is PendingObject.Inline -> {
                    if (obj.bytes.size.toLong() > config.maxObjectBytes) return EnginePlan.Conflict("Inline object exceeds cap.")
                    val digest = FlogHashing.sha256Hex(obj.bytes)
                    if (obj.expectedSha256 != null && obj.expectedSha256 != digest) return EnginePlan.Conflict("SHA-256 mismatch.")
                    emptyList<ObjectSliceLocator>() to digest
                }
                is PendingObject.Staged -> {
                    val staged = state.stagedObjects[key] ?: return EnginePlan.Conflict("No staged chunks for '${obj.objectId.value}'.")
                    verifyStagedChunks(ch, obj, staged, config) ?: return EnginePlan.Conflict("Invalid staged object '${obj.objectId.value}'.")
                }
            }
            prepared += Triple(obj, resolved.first, resolved.second)
        }
        return EnginePlan.Ok(
            prepared.map { (obj, existingSlices, hex) ->
                val slices = if (obj is PendingObject.Inline) {
                    appendDataSlices(ch, treeIdHash, state, obj.streamId, obj.objectId, 0, obj.bytes, config)
                } else {
                    existingSlices
                }
                val len = if (obj is PendingObject.Inline) obj.bytes.size.toLong() else (obj as PendingObject.Staged).totalLength
                ObjectManifestEntry(obj.streamId, obj.objectId, obj.mediaType, len, hex, slices)
            },
        )
    }

    private fun verifyStagedChunks(
        ch: PlatformAppendChannel,
        obj: PendingObject.Staged,
        staged: Map<Int, StagedChunkEntry>,
        config: FlogConfig,
    ): Pair<List<ObjectSliceLocator>, String>? {
        if (staged.isEmpty()) return null
        val sha = StreamingSha256(); val flat = mutableListOf<ObjectSliceLocator>(); var total = 0L
        for (idx in 0 until staged.size) {
            val entry = staged[idx] ?: return null
            total += entry.byteCount
            for (slice in entry.slices) {
                val frame = FlogRecovery.readSingleFrame(ch, slice.dataFrameOffset) ?: return null
                if (frame.trailer.payloadChecksum != slice.chunkCrc32c) return null
                sha.update(FlogPayloadCodec.decodeDataPayload(frame.payload).data)
                flat += slice
            }
        }
        if (total != obj.totalLength || total > config.maxObjectBytes) return null
        val hex = sha.digestHex()
        return if (obj.expectedSha256 == null || obj.expectedSha256 == hex) flat to hex else null
    }

    fun appendDataSlices(
        ch: PlatformAppendChannel,
        treeIdHash: ByteArray,
        state: FlogTreeState,
        streamId: StreamId,
        objectId: ObjectId,
        logicalIdx: Int,
        data: ByteArray,
        config: FlogConfig,
    ): List<ObjectSliceLocator> {
        if (data.isEmpty()) return emptyList()
        val slices = mutableListOf<ObjectSliceLocator>()
        val flags = if (state.treeId == TreeId.HOST) FlogWireFormat.FLAG_HOST_STREAM else 0
        var offset = 0; var sliceIdx = 0
        while (offset < data.size) {
            val len = minOf(config.chunkSliceBytes, data.size - offset)
            val payload = FlogPayloadCodec.encodeDataPayload(
                DataChunkPayload(streamId, objectId, logicalIdx, sliceIdx++, data.copyOfRange(offset, offset + len)),
            )
            val frame = FlogFrameCodec.encodeFrame(
                FlogWireFormat.FRAME_KIND_DATA, flags, treeIdHash, state.treeRevision, state.ownerEpoch,
                state.lastFrameOffset, payload, ch.size(), alignToSector = false,
            )
            val off = ch.appendAll(frame.bytes)
            state.lastFrameOffset = off; state.lastValidEndOffset = off + frame.bytes.size.toLong()
            slices += ObjectSliceLocator(off, len, frame.payloadChecksum)
            offset += len
        }
        return slices
    }

    fun appendTailSummary(
        ch: PlatformAppendChannel,
        treeIdHash: ByteArray,
        state: FlogTreeState,
        forceBarrier: Boolean,
        alignToSector: Boolean,
    ) {
        val tsPayload = FlogPayloadCodec.encodeTailSummaryPayload(
            TailSummaryPayload(
                state.summaries.values.maxOfOrNull { it.updatedAtEpochMillis } ?: 0L, state.lastCommitFrameOffset,
                state.lastSummaryOffset, state.pendingWorkCount(), state.summaries.values.toList(), state.snapshotTailWindows(),
            ),
        )
        val flags = (if (forceBarrier) FlogWireFormat.FLAG_BARRIER else 0) or
            (if (state.treeId == TreeId.HOST) FlogWireFormat.FLAG_HOST_STREAM else 0)
        val frame = FlogFrameCodec.encodeFrame(
            FlogWireFormat.FRAME_KIND_TAIL_SUMMARY, flags, treeIdHash, state.treeRevision, state.ownerEpoch,
            state.lastFrameOffset, tsPayload, ch.size(), alignToSector = forceBarrier && alignToSector,
        )
        val off = ch.appendAll(frame.bytes)
        state.lastFrameOffset = off; state.lastSummaryOffset = off; state.lastValidEndOffset = off + frame.bytes.size.toLong()
        state.commitsSinceSummary = 0; state.windowsSinceSummary.clear()
        if (forceBarrier) {
            ch.force(true)
            val pub = FlogFrameCodec.encodePubMarker(state.treeRevision, frame.header.headerChecksum, frame.payloadChecksum)
            state.lastPublishedEndOffset = ch.appendAll(pub) + pub.size.toLong()
            state.durableRevision = state.treeRevision
        }
    }
}
