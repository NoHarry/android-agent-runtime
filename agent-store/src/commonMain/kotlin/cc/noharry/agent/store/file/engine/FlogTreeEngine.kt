package cc.noharry.agent.store.file.engine

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.*
import cc.noharry.agent.store.file.codec.*
import cc.noharry.agent.store.file.platform.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class FlogTreeHandle(val treeId: TreeId, val lockPath: String, val flogPath: String) {
    val mutex: Mutex = Mutex()
    var activeLock: OwnerLockHandle? = null
    var appendChannel: PlatformAppendChannel? = null
    var state: FlogTreeState? = null
    var holderHint: String? = null
    var quarantineReason: String? = null
    var dirtyWrite: Boolean = false
    val treeIdHash: ByteArray = FlogHashing.treeIdHash16(treeId)
    fun isValid(): Boolean = activeLock?.isHeld == true && appendChannel != null
    val isLeased: Boolean get() = isValid()
}

/** Single-tree `.flog` owner lifecycle: lock-first genesis, lease acquire/release, staging, commit, and delete. */
internal class FlogTreeEngine(
    private val fileStore: PlatformFileStore,
    private val config: FlogConfig,
    private val ownerId: String = PlatformFileStore.DEFAULT_LOCK_OWNER,
) {
    val sectorAlignBarriers: Boolean get() = config.sectorAlignBarriers ?: fileStore.capabilities.defaultSectorAlignBarriers
    val requirePublishedOnRead: Boolean get() = config.defaultDurability != DurabilityMode.NO_SYNC

    fun effectiveDurability(req: DurabilityMode): DurabilityMode = when (config.defaultDurability) {
        DurabilityMode.STRICT_SYNC -> DurabilityMode.STRICT_SYNC
        DurabilityMode.NO_SYNC -> if (req == DurabilityMode.STRICT_SYNC) DurabilityMode.STRICT_SYNC else DurabilityMode.NO_SYNC
        DurabilityMode.BARRIER_SYNC -> req
    }

    /** Inspects an existing `.flog` strictly while holding the tree's OS ownership lock, cleaning up 0-byte/interrupted-genesis stubs. */
    fun inspectExistingUnderLock(handle: FlogTreeHandle): GenesisInspection =
        FlogGenesis.inspectExistingUnderLock(fileStore, handle, sectorAlignBarriers, requirePublishedOnRead)

    /** Writes a fresh rev-0 genesis frame strictly while holding the tree's OS ownership lock. */
    fun createGenesis(flogPath: String, lockPath: String, req: CreateTreeRequest): SessionSummaryRecord =
        FlogGenesis.writeGenesisUnderLock(fileStore, config, sectorAlignBarriers, flogPath, lockPath, req)

    suspend fun acquire(handle: FlogTreeHandle, holderHint: String?, createLease: (Long) -> TreeLease): AcquireResult =
        handle.mutex.withLock {
            handle.quarantineReason?.let { return@withLock AcquireResult.Corrupt(it) }
            if (handle.isValid()) return@withLock AcquireResult.Busy(handle.holderHint)
            if (handle.activeLock != null || handle.appendChannel != null) closeActiveOwnerResources(handle, writeQuiescentSummary = false)
            if (!fileStore.exists(handle.flogPath)) return@withLock AcquireResult.Corrupt("Unknown tree '${handle.treeId.value}'.")
            FlogPaths.parentOf(handle.lockPath)?.let { fileStore.mkdirs(it, syncNewParents = false) }
            val lock = fileStore.tryAcquireLock(handle.lockPath, ownerId) ?: return@withLock AcquireResult.Busy(handle.holderHint)
            var ch: PlatformAppendChannel? = null
            try {
                ch = fileStore.openAppendChannel(handle.flogPath, createIfMissing = false)
                val rec = when (val r = FlogRecovery.recoverForOwner(ch, handle.treeId, sectorAlignBarriers, requirePublishedOnRead)) {
                    is RecoveryResult.Corrupt -> { handle.quarantineReason = r.reason; return@withLock AcquireResult.Corrupt(r.reason) }
                    is RecoveryResult.Ok -> r.state
                }
                if (rec.deleted) return@withLock AcquireResult.Deleted
                val nextEpoch = maxOf(lock.readEpochHeader() ?: 0L, rec.ownerEpoch) + 1L
                lock.writeEpochHeader(nextEpoch); rec.ownerEpoch = nextEpoch
                handle.activeLock = lock; handle.appendChannel = ch; handle.state = rec
                handle.holderHint = holderHint; handle.dirtyWrite = false; ch = null
                AcquireResult.Acquired(createLease(nextEpoch))
            } finally {
                if (ch != null) runCatching { ch.close() }
                if (handle.activeLock !== lock) runCatching { lock.close() }
            }
        }

    suspend fun releaseLease(handle: FlogTreeHandle, epoch: Long) = handle.mutex.withLock {
        if ((handle.activeLock != null || handle.appendChannel != null) && handle.state?.ownerEpoch == epoch) {
            closeActiveOwnerResources(handle, writeQuiescentSummary = handle.isValid())
        }
    }

    suspend fun quiesceHandle(handle: FlogTreeHandle) = handle.mutex.withLock {
        if (handle.activeLock != null || handle.appendChannel != null) {
            closeActiveOwnerResources(handle, writeQuiescentSummary = handle.isValid())
        }
    }

    private fun closeActiveOwnerResources(handle: FlogTreeHandle, writeQuiescentSummary: Boolean) {
        val ch = handle.appendChannel; val state = handle.state
        try {
            if (writeQuiescentSummary && !handle.dirtyWrite && ch != null && state != null && !state.deleted &&
                handle.quarantineReason == null && state.commitsSinceSummary > 0
            ) {
                runCatching { FlogObjectStager.appendTailSummary(ch, handle.treeIdHash, state, requirePublishedOnRead, sectorAlignBarriers) }
            }
        } finally {
            handle.appendChannel = null; handle.holderHint = null; handle.dirtyWrite = false
            val lock = handle.activeLock; handle.activeLock = null
            if (ch != null) runCatching { ch.close() }
            if (lock != null) runCatching { lock.close() }
        }
    }

    private inline fun <T> guardedAppend(handle: FlogTreeHandle, ch: PlatformAppendChannel, safeEnd: Long, block: () -> T): T = try {
        block()
    } catch (e: StorageDiskFullException) {
        handle.dirtyWrite = true; runCatching { ch.truncate(safeEnd) }; throw e
    } catch (e: StorageIoException) {
        handle.dirtyWrite = true; runCatching { ch.truncate(safeEnd) }; throw e
    }

    private fun appendCommitFrame(handle: FlogTreeHandle, ch: PlatformAppendChannel, state: FlogTreeState, frame: EncodedFrame, isBarrier: Boolean): Long {
        val prevEnd = maxOf(state.lastValidEndOffset, state.lastPublishedEndOffset)
        val off = guardedAppend(handle, ch, prevEnd) { ch.appendAll(frame.bytes) }
        if (isBarrier) {
            try {
                ch.force(true)
                val pub = FlogFrameCodec.encodePubMarker(frame.header.treeRevision, frame.header.headerChecksum, frame.payloadChecksum)
                state.lastPublishedEndOffset = guardedAppend(handle, ch, off + frame.bytes.size.toLong()) { ch.appendAll(pub) } + pub.size.toLong()
                state.durableRevision = frame.header.treeRevision
            } catch (e: StorageDiskFullException) { handle.dirtyWrite = true; throw e }
            catch (e: StorageIoException) { handle.dirtyWrite = true; throw e }
        }
        return off
    }

    suspend fun stageObjectChunk(
        handle: FlogTreeHandle,
        authority: WriteAuthority,
        streamId: StreamId,
        objectId: ObjectId,
        chunkIndex: Int,
        data: ByteArray,
    ): StageChunkResult = handle.mutex.withLock {
        if (chunkIndex < 0) return@withLock StageChunkResult.Conflict("chunkIndex must not be negative.")
        handle.quarantineReason?.let { return@withLock StageChunkResult.Corrupt(it) }
        if (handle.dirtyWrite) return@withLock StageChunkResult.Conflict("Tree dirty after I/O error; release and re-acquire.")
        checkOwnedAuthority(handle, authority)?.let { return@withLock mapCommitErrToStage(it) }
        val state = handle.state ?: return@withLock StageChunkResult.Conflict("Tree is not open.")
        val ch = handle.appendChannel ?: return@withLock StageChunkResult.Conflict("Tree is not leased.")
        val key = FlogObjectKey(streamId, objectId)
        if (key in state.publishedObjects) return@withLock StageChunkResult.Conflict("Object '${objectId.value}' is already published.")
        val map = state.stagedObjects.getOrPut(key) { linkedMapOf() }
        val nextTotal = map.values.sumOf { it.byteCount } - (map[chunkIndex]?.byteCount ?: 0L) + data.size.toLong()
        if (nextTotal > config.maxObjectBytes) return@withLock StageChunkResult.Conflict("Staged object exceeds ${config.maxObjectBytes} bytes.")
        val safeEnd = maxOf(state.lastValidEndOffset, state.lastPublishedEndOffset)
        val slices = guardedAppend(handle, ch, safeEnd) {
            FlogObjectStager.appendDataSlices(ch, handle.treeIdHash, state, streamId, objectId, chunkIndex, data, config)
        }
        map[chunkIndex] = StagedChunkEntry(slices, data.size.toLong())
        StageChunkResult.Staged(objectId, chunkIndex, data.size)
    }

    suspend fun commit(
        handle: FlogTreeHandle,
        change: SessionChange,
        sessionExistsGlobally: (SessionId) -> Boolean,
        aliasHolderGlobally: (String) -> SessionId?,
    ): CommitResult = handle.mutex.withLock {
        handle.quarantineReason?.let { return@withLock CommitResult.Corrupt(it) }
        if (handle.dirtyWrite) return@withLock CommitResult.Conflict("Tree dirty after I/O error; release and re-acquire.")
        if (change.authority == WriteAuthority.Ingress && !handle.isLeased) {
            if (handle.activeLock != null || handle.appendChannel != null) {
                closeActiveOwnerResources(handle, writeQuiescentSummary = false)
            }
            return@withLock commitIngressUnleased(handle, change, sessionExistsGlobally, aliasHolderGlobally)
        }
        checkOwnedAuthority(handle, change.authority)?.let { return@withLock it }
        val state = handle.state ?: return@withLock CommitResult.Conflict("Tree is not open.")
        val ch = handle.appendChannel ?: return@withLock CommitResult.Conflict("Tree is not leased.")
        executeCommitOnChannel(handle, ch, state, change, sessionExistsGlobally, aliasHolderGlobally)
    }

    private fun commitIngressUnleased(
        handle: FlogTreeHandle,
        change: SessionChange,
        sessionExistsGlobally: (SessionId) -> Boolean,
        aliasHolderGlobally: (String) -> SessionId?,
    ): CommitResult {
        if (!fileStore.exists(handle.flogPath)) return CommitResult.Conflict("Unknown tree '${handle.treeId.value}'.")
        FlogPaths.parentOf(handle.lockPath)?.let { fileStore.mkdirs(it, syncNewParents = false) }
        val lock = fileStore.tryAcquireLock(handle.lockPath, ownerId) ?: return CommitResult.StoreBusy
        var ch: PlatformAppendChannel? = null
        try {
            ch = fileStore.openAppendChannel(handle.flogPath, createIfMissing = false)
            val state = when (val r = FlogRecovery.recoverForOwner(ch, handle.treeId, sectorAlignBarriers, requirePublishedOnRead)) {
                is RecoveryResult.Corrupt -> { handle.quarantineReason = r.reason; return CommitResult.Corrupt(r.reason) }
                is RecoveryResult.Ok -> r.state
            }
            if (state.deleted) return CommitResult.Conflict("Tree '${handle.treeId.value}' is deleted.")
            handle.state = state
            return executeCommitOnChannel(handle, ch, state, change, sessionExistsGlobally, aliasHolderGlobally)
        } finally {
            handle.dirtyWrite = false; if (ch != null) runCatching { ch.close() }; runCatching { lock.close() }
        }
    }

    private fun executeCommitOnChannel(
        handle: FlogTreeHandle,
        ch: PlatformAppendChannel,
        state: FlogTreeState,
        change: SessionChange,
        sessionExistsGlobally: (SessionId) -> Boolean,
        aliasHolderGlobally: (String) -> SessionId?,
    ): CommitResult {
        state.receipts[change.operationId]?.let { prior ->
            return if (prior.inputDigest == change.inputDigest) CommitResult.Duplicate(prior)
            else CommitResult.Conflict("OperationId '${change.operationId.value}' already committed with different digest.")
        }
        for ((sid, expected) in change.expectedHeads) {
            val actual = state.headSeq(sid)
            if (actual != expected) return CommitResult.Conflict("Head mismatch for '${sid.value}': expected $expected, actual $actual.")
        }
        (planFlogWork(state, change.work) as? EnginePlan.Conflict)?.let { return CommitResult.Conflict(it.reason) }
        (planFlogSummaries(state, change.summaryPatch, sessionExistsGlobally, aliasHolderGlobally) as? EnginePlan.Conflict)
            ?.let { return CommitResult.Conflict(it.reason) }
        val safeEnd = maxOf(state.lastValidEndOffset, state.lastPublishedEndOffset)
        val manifests = when (val objPlan = guardedAppend(handle, ch, safeEnd) {
            FlogObjectStager.validateAndBuildManifests(ch, handle.treeIdHash, state, change.objects, config)
        }) {
            is EnginePlan.Conflict -> return CommitResult.Conflict(objPlan.reason)
            is EnginePlan.Ok -> objPlan.value
        }
        return writeAndApplyCommit(handle, ch, state, change, manifests)
    }

    private fun writeAndApplyCommit(
        handle: FlogTreeHandle,
        ch: PlatformAppendChannel,
        state: FlogTreeState,
        change: SessionChange,
        manifests: List<ObjectManifestEntry>,
    ): CommitResult.Committed {
        val nextRev = state.treeRevision + 1L
        val assigned = linkedMapOf<StreamId, Long>(); val heads = LinkedHashMap(state.streamHeads)
        val events = change.events.map { p ->
            val seq = (heads[p.streamId] ?: 0L) + 1L; heads[p.streamId] = seq; assigned[p.streamId] = seq
            StoredEvent(p.streamId, seq, nextRev, p.turnId, p.spanId, p.type, p.recordedAtEpochMillis, p.payloadJson)
        }
        val headEntries = (change.expectedHeads.keys + assigned.keys).map { sid ->
            CommitHeadEntry(sid, change.expectedHeads[sid] ?: state.headSeq(sid), heads[sid] ?: state.headSeq(sid))
        }
        val commitPayload = CommitPayload(
            change.committedAtEpochMillis, state.lastSummaryOffset, change.operationId, change.inputDigest,
            authorityByte(change.authority), headEntries, events, emptyList(), manifests, change.work, change.summaryPatch,
        )
        val encoded = FlogPayloadCodec.encodeCommitPayload(commitPayload)
        val isBarrier = effectiveDurability(change.durability) != DurabilityMode.NO_SYNC
        val flags = (if (isBarrier) FlogWireFormat.FLAG_BARRIER else 0) or
            (if (change.summaryPatch != null) FlogWireFormat.FLAG_HAS_SUMMARY_DELTA else 0) or
            (if (manifests.isNotEmpty()) FlogWireFormat.FLAG_HAS_OBJECT_REFS else 0) or
            (if (handle.treeId == TreeId.HOST) FlogWireFormat.FLAG_HOST_STREAM else 0)
        val frame = FlogFrameCodec.encodeFrame(
            FlogWireFormat.FRAME_KIND_COMMIT, flags, handle.treeIdHash, nextRev, state.ownerEpoch,
            state.lastFrameOffset, encoded.bytes, ch.size(), alignToSector = isBarrier && sectorAlignBarriers,
        )
        val frameOff = appendCommitFrame(handle, ch, state, frame, isBarrier)
        applyCommitToTreeState(state, frameOff, frame.header, commitPayload.copy(eventDirectory = encoded.eventDirectory))
        manifests.forEach { state.stagedObjects.remove(FlogObjectKey(it.streamId, it.objectId)) }
        if (state.commitsSinceSummary >= config.tailSummaryInterval) {
            val end = maxOf(state.lastValidEndOffset, state.lastPublishedEndOffset)
            guardedAppend(handle, ch, end) { FlogObjectStager.appendTailSummary(ch, handle.treeIdHash, state, requirePublishedOnRead, sectorAlignBarriers) }
        }
        return CommitResult.Committed(nextRev, assigned, state.receipts.getValue(change.operationId))
    }

    suspend fun deleteTree(handle: FlogTreeHandle, authority: WriteAuthority?, deletedAt: Long): DeleteTreeResult =
        handle.mutex.withLock {
            if (!fileStore.exists(handle.flogPath)) return@withLock DeleteTreeResult.NotFound
            if (handle.isValid()) return@withLock deleteWhileLeased(handle, authority, deletedAt)
            if (handle.activeLock != null || handle.appendChannel != null) closeActiveOwnerResources(handle, writeQuiescentSummary = false)
            if (authority is WriteAuthority.TreeOwner || authority is WriteAuthority.HostOwner) {
                return@withLock DeleteTreeResult.StaleEpoch(readCurrentEpochHint(handle))
            }
            FlogPaths.parentOf(handle.lockPath)?.let { fileStore.mkdirs(it, syncNewParents = false) }
            val lock = fileStore.tryAcquireLock(handle.lockPath, ownerId) ?: return@withLock DeleteTreeResult.Busy(handle.holderHint)
            var ch: PlatformAppendChannel? = null
            try {
                ch = fileStore.openAppendChannel(handle.flogPath, createIfMissing = false)
                val state = when (val r = FlogRecovery.recoverForOwner(ch, handle.treeId, sectorAlignBarriers, requirePublishedOnRead)) {
                    is RecoveryResult.Corrupt -> { handle.quarantineReason = r.reason; return@withLock DeleteTreeResult.Busy(r.reason) }
                    is RecoveryResult.Ok -> r.state
                }
                if (state.deleted) return@withLock DeleteTreeResult.Deleted(handle.treeId)
                val nextEpoch = maxOf(lock.readEpochHeader() ?: 0L, state.ownerEpoch) + 1L
                lock.writeEpochHeader(nextEpoch); state.ownerEpoch = nextEpoch
                writeTombstoneCommit(handle, ch, state, deletedAt); handle.state = state
                DeleteTreeResult.Deleted(handle.treeId)
            } finally { handle.dirtyWrite = false; if (ch != null) runCatching { ch.close() }; runCatching { lock.close() } }
        }

    private fun deleteWhileLeased(handle: FlogTreeHandle, authority: WriteAuthority?, deletedAt: Long): DeleteTreeResult {
        val state = handle.state ?: return DeleteTreeResult.Busy(handle.holderHint)
        val valid = when (authority) {
            null, WriteAuthority.Ingress -> return DeleteTreeResult.Busy(handle.holderHint)
            is WriteAuthority.TreeOwner -> authority.treeId == handle.treeId && authority.epoch == state.ownerEpoch
            is WriteAuthority.HostOwner -> handle.treeId == TreeId.HOST && authority.epoch == state.ownerEpoch
        }
        if (!valid) return DeleteTreeResult.StaleEpoch(state.ownerEpoch)
        val ch = handle.appendChannel ?: return DeleteTreeResult.Busy(handle.holderHint)
        try {
            if (!state.deleted) {
                writeTombstoneCommit(handle, ch, state, deletedAt)
                val bumped = state.ownerEpoch + 1L; state.ownerEpoch = bumped; handle.activeLock?.writeEpochHeader(bumped)
            }
            return DeleteTreeResult.Deleted(handle.treeId)
        } finally { closeActiveOwnerResources(handle, writeQuiescentSummary = false) }
    }

    private fun writeTombstoneCommit(handle: FlogTreeHandle, ch: PlatformAppendChannel, state: FlogTreeState, deletedAt: Long) {
        val nextRev = state.treeRevision + 1L
        val commitPayload = CommitPayload(
            deletedAt, state.lastSummaryOffset, OperationId("__delete__:${handle.treeId.value}:$nextRev"),
            "delete:$nextRev", FlogWireFormat.AUTHORITY_SYSTEM_DELETE, markDeleted = true,
        )
        val encoded = FlogPayloadCodec.encodeCommitPayload(commitPayload)
        val barrier = config.defaultDurability != DurabilityMode.NO_SYNC
        val flags = FlogWireFormat.FLAG_TOMBSTONE or FlogWireFormat.FLAG_HAS_SUMMARY_DELTA or
            (if (barrier) FlogWireFormat.FLAG_BARRIER else 0) or (if (handle.treeId == TreeId.HOST) FlogWireFormat.FLAG_HOST_STREAM else 0)
        val frame = FlogFrameCodec.encodeFrame(
            FlogWireFormat.FRAME_KIND_COMMIT, flags, handle.treeIdHash, nextRev, state.ownerEpoch,
            state.lastFrameOffset, encoded.bytes, ch.size(), alignToSector = barrier && sectorAlignBarriers,
        )
        applyCommitToTreeState(state, appendCommitFrame(handle, ch, state, frame, barrier), frame.header, commitPayload)
    }

    private fun checkOwnedAuthority(handle: FlogTreeHandle, authority: WriteAuthority): CommitResult? {
        val state = handle.state
        if (state != null && state.deleted) return CommitResult.Conflict("Tree '${handle.treeId.value}' is deleted.")
        val valid = handle.isValid()
        if (!valid && (handle.activeLock != null || handle.appendChannel != null)) {
            closeActiveOwnerResources(handle, writeQuiescentSummary = false)
        }
        return when (authority) {
            is WriteAuthority.TreeOwner -> when {
                authority.treeId != handle.treeId -> CommitResult.Conflict("TreeOwner '${authority.treeId.value}' != '${handle.treeId.value}'.")
                !valid || state == null || state.ownerEpoch != authority.epoch -> CommitResult.StaleEpoch(maxOf(state?.ownerEpoch ?: 0L, readCurrentEpochHint(handle)))
                else -> null
            }
            is WriteAuthority.HostOwner -> when {
                handle.treeId != TreeId.HOST -> CommitResult.Conflict("HostOwner cannot mutate non-host tree '${handle.treeId.value}'.")
                !valid || state == null || state.ownerEpoch != authority.epoch -> CommitResult.StaleEpoch(maxOf(state?.ownerEpoch ?: 0L, readCurrentEpochHint(handle)))
                else -> null
            }
            WriteAuthority.Ingress -> null
        }
    }

    private fun readCurrentEpochHint(handle: FlogTreeHandle): Long {
        val cached = handle.state?.ownerEpoch ?: 0L
        val fromLock = runCatching { fileStore.readLockEpochHint(handle.lockPath) }.getOrNull() ?: 0L
        return maxOf(cached, fromLock)
    }

    private fun authorityByte(a: WriteAuthority): Byte = when (a) {
        is WriteAuthority.TreeOwner -> FlogWireFormat.AUTHORITY_TREE_OWNER
        is WriteAuthority.HostOwner -> FlogWireFormat.AUTHORITY_HOST_OWNER
        WriteAuthority.Ingress -> FlogWireFormat.AUTHORITY_INGRESS
    }

    private fun mapCommitErrToStage(err: CommitResult): StageChunkResult = when (err) {
        is CommitResult.StaleEpoch -> StageChunkResult.StaleEpoch(err.currentEpoch)
        is CommitResult.Conflict -> StageChunkResult.Conflict(err.reason)
        is CommitResult.Corrupt -> StageChunkResult.Corrupt(err.reason)
        else -> StageChunkResult.Conflict("Staging rejected.")
    }
}
