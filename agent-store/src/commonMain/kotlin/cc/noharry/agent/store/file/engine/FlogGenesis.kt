package cc.noharry.agent.store.file.engine

import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.CommitPayload
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogHashing
import cc.noharry.agent.store.file.codec.FlogPayloadCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.FlogPaths
import cc.noharry.agent.store.file.platform.PlatformFileStore

internal sealed interface GenesisInspection {
    data object NeedsGenesis : GenesisInspection
    data class Existing(val state: FlogTreeState) : GenesisInspection
    data class Corrupt(val reason: String) : GenesisInspection
}

/** Lock-protected tree genesis inspection, stub recovery, and rev-0 frame writer. */
internal object FlogGenesis {
    fun inspectExistingUnderLock(
        fileStore: PlatformFileStore,
        handle: FlogTreeHandle,
        sectorAlignBarriers: Boolean,
        requirePublishedOnRead: Boolean,
    ): GenesisInspection {
        if (!fileStore.exists(handle.flogPath)) return GenesisInspection.NeedsGenesis
        val ch = fileStore.openAppendChannel(handle.flogPath, createIfMissing = false)
        return try {
            if (ch.size() == 0L) return GenesisInspection.NeedsGenesis
            when (val r = FlogRecovery.recoverForOwner(ch, handle.treeId, sectorAlignBarriers, requirePublishedOnRead)) {
                is RecoveryResult.Ok -> GenesisInspection.Existing(r.state)
                is RecoveryResult.Corrupt -> {
                    val isStub = r.reason.startsWith("CORRUPT: empty .flog") ||
                        r.reason.startsWith("CORRUPT: missing valid genesis")
                    if (isStub) {
                        ch.truncate(0L)
                        ch.force(true)
                        GenesisInspection.NeedsGenesis
                    } else {
                        GenesisInspection.Corrupt(r.reason)
                    }
                }
            }
        } finally {
            runCatching { ch.close() }
        }
    }

    fun writeGenesisUnderLock(
        fileStore: PlatformFileStore,
        config: FlogConfig,
        sectorAlignBarriers: Boolean,
        flogPath: String,
        lockPath: String,
        req: CreateTreeRequest,
    ): SessionSummaryRecord {
        FlogPaths.parentOf(flogPath)?.let { fileStore.mkdirs(it, syncNewParents = true) }
        FlogPaths.parentOf(lockPath)?.let { fileStore.mkdirs(it, syncNewParents = true) }
        val root = NewSessionSummary(req.rootSessionId, null, req.alias, req.workspaceId, req.title, req.userTitleSet, req.pinned, req.createdAtEpochMillis)
        val payload = FlogPayloadCodec.encodeCommitPayload(
            CommitPayload(
                req.createdAtEpochMillis, -1L, OperationId("__create__:${req.treeId.value}"), "create:${req.rootSessionId.value}",
                FlogWireFormat.AUTHORITY_SYSTEM_CREATE, summaryPatch = SummaryPatch(createdSessions = listOf(root)),
            ),
        )
        val barrier = config.defaultDurability != DurabilityMode.NO_SYNC
        val flags = FlogWireFormat.FLAG_HAS_SUMMARY_DELTA or
            (if (barrier) FlogWireFormat.FLAG_BARRIER else 0) or
            (if (req.treeId == TreeId.HOST) FlogWireFormat.FLAG_HOST_STREAM else 0)
        val frame = FlogFrameCodec.encodeFrame(
            FlogWireFormat.FRAME_KIND_COMMIT, flags, FlogHashing.treeIdHash16(req.treeId),
            0L, 0L, -1L, payload.bytes, 0L, alignToSector = barrier && sectorAlignBarriers,
        )
        val ch = fileStore.openAppendChannel(flogPath, createIfMissing = true)
        try {
            if (ch.size() != 0L) ch.truncate(0L)
            ch.appendAll(frame.bytes)
            if (barrier) {
                ch.force(true)
                ch.appendAll(FlogFrameCodec.encodePubMarker(0L, frame.header.headerChecksum, frame.payloadChecksum))
            }
        } finally {
            ch.close()
        }
        if (barrier && fileStore.capabilities.supportsDirSync) {
            FlogPaths.parentOf(flogPath)?.let { fileStore.syncDirectory(it) }
        }
        return SessionSummaryRecord(
            req.rootSessionId, req.treeId, null, req.alias, req.workspaceId, req.title,
            req.userTitleSet, req.pinned, 0L, 0L, req.createdAtEpochMillis, req.createdAtEpochMillis,
        )
    }
}
