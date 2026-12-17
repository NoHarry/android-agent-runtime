package cc.noharry.agent.store.file.engine

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.*
import cc.noharry.agent.store.file.catalog.FlogCatalog
import cc.noharry.agent.store.file.platform.*
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-Kotlin `.flog` file-backed implementation of [SessionStore].
 *
 * Uses one authoritative `.flog` file + one permanent `.lock` file per session tree, a dedicated `host/events.flog`
 * for [TreeId.HOST], and a 100% disposable `cache/catalog.bin` snapshot never touched on the commit hot path.
 */
@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAgentRuntimeApi
class FlogSessionStore internal constructor(
    private val profileRoot: String,
    private val config: FlogConfig,
    private val fileStore: PlatformFileStore,
    private val ioDispatcher: CoroutineDispatcher,
) : SessionStore {
    constructor(profileRoot: String, config: FlogConfig = FlogConfig()) : this(
        profileRoot, config, defaultPlatformFileStore(), defaultFileIoDispatcher,
    )

    internal val ownerId: String = "flog-store-${STORE_OWNER_SEQ.fetchAndAdd(1L) + 1L}"
    private val registryMutex = Mutex()
    private val namespaceMutex = Mutex()
    private val handles = linkedMapOf<TreeId, FlogTreeHandle>()
    private val engine = FlogTreeEngine(fileStore, config, ownerId)
    private val catalog = FlogCatalog(profileRoot, fileStore, config, ioDispatcher)
    private var closed = false

    override suspend fun createTree(request: CreateTreeRequest): CreateTreeResult = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(request.treeId)
        if (request.treeId != TreeId.HOST) catalog.ensureInitialized()
        val handle = getOrCreateHandle(request.treeId)
        handle.mutex.withLock { createTreeLocked(handle, request) }
    }

    private suspend fun createTreeLocked(handle: FlogTreeHandle, request: CreateTreeRequest): CreateTreeResult {
        if (handle.isValid()) {
            return if (handle.state?.deleted == true) CreateTreeResult.Tombstoned(request.treeId)
            else CreateTreeResult.AlreadyExists(request.treeId)
        }
        FlogPaths.parentOf(handle.lockPath)?.let { fileStore.mkdirs(it, syncNewParents = true) }
        val lock = acquireGenesisLock(handle) ?: return existingResultOrBusy(handle, request.treeId)
        return try {
            when (val inspected = engine.inspectExistingUnderLock(handle)) {
                is GenesisInspection.Existing -> {
                    if (request.treeId != TreeId.HOST) catalog.upsertTreeSummaries(request.treeId, inspected.state.summaries.values)
                    if (inspected.state.deleted) CreateTreeResult.Tombstoned(request.treeId)
                    else CreateTreeResult.AlreadyExists(request.treeId)
                }
                is GenesisInspection.Corrupt -> CreateTreeResult.Conflict(inspected.reason)
                GenesisInspection.NeedsGenesis -> createNewTreeUnderLock(handle, request)
            }
        } finally {
            runCatching { lock.close() }
        }
    }

    private suspend fun createNewTreeUnderLock(handle: FlogTreeHandle, request: CreateTreeRequest): CreateTreeResult {
        val needsNamespaceLock = request.treeId != TreeId.HOST && !request.alias.isNullOrBlank()
        val body: suspend () -> CreateTreeResult = {
            if (request.treeId != TreeId.HOST) {
                if (catalog.hasSession(request.rootSessionId)) {
                    CreateTreeResult.Conflict("Session '${request.rootSessionId.value}' already exists.")
                } else if (request.alias != null && catalog.activeAliasHolder(request.alias) != null) {
                    CreateTreeResult.Conflict("Alias '${request.alias}' is already active.")
                } else {
                    persistGenesis(handle, request)
                }
            } else {
                persistGenesis(handle, request)
            }
        }
        return if (needsNamespaceLock) {
            withNamespaceLock(onBusy = { CreateTreeResult.Conflict("Namespace lock busy while registering alias '${request.alias}'.") }, block = body)
        } else {
            body()
        }
    }

    private suspend fun persistGenesis(handle: FlogTreeHandle, request: CreateTreeRequest): CreateTreeResult {
        val summary = engine.createGenesis(handle.flogPath, handle.lockPath, request)
        if (request.treeId != TreeId.HOST) {
            catalog.upsertTreeSummaries(request.treeId, listOf(summary))
            if (request.rootSessionId.value != request.treeId.value) catalog.bumpNonDirectSessionStamp()
        }
        return CreateTreeResult.Created(summary)
    }

    private suspend fun acquireGenesisLock(handle: FlogTreeHandle): OwnerLockHandle? {
        repeat(GENESIS_LOCK_ATTEMPTS) { attempt ->
            fileStore.tryAcquireLock(handle.lockPath, ownerId)?.let { return it }
            if (fileStore.exists(handle.flogPath) && scanColdTree(handle) != null) return null
            if (attempt + 1 < GENESIS_LOCK_ATTEMPTS) delay(GENESIS_LOCK_DELAY_MS)
        }
        return fileStore.tryAcquireLock(handle.lockPath, ownerId)
    }

    private suspend fun existingResultOrBusy(handle: FlogTreeHandle, treeId: TreeId): CreateTreeResult {
        val existing = scanColdTree(handle)
        if (existing != null) {
            if (treeId != TreeId.HOST) catalog.upsertTreeSummaries(treeId, existing.summaries.values)
            return if (existing.deleted) CreateTreeResult.Tombstoned(treeId) else CreateTreeResult.AlreadyExists(treeId)
        }
        return CreateTreeResult.Conflict("Tree '${treeId.value}' is currently locked by another process.")
    }

    override suspend fun acquire(treeId: TreeId, holderHint: String?): AcquireResult = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(treeId)
        val handle = getOrCreateHandle(treeId)
        val result = engine.acquire(handle, holderHint) { epoch -> FlogTreeLease(handle, epoch) }
        if (result is AcquireResult.Acquired && treeId != TreeId.HOST) {
            handle.state?.summaries?.values?.let { catalog.upsertTreeSummaries(treeId, it) }
        }
        result
    }

    override suspend fun loadEvents(
        treeId: TreeId,
        streamId: StreamId,
        afterSeq: Long,
        turnId: TurnId?,
        limit: Int?,
    ): List<StoredEvent> {
        require(afterSeq >= 0L) { "afterSeq must not be negative." }
        require(limit == null || limit >= 0) { "limit must not be negative." }
        return withContext(ioDispatcher) {
            ensureOpen()
            FlogPaths.validateTreeId(treeId)
            val handle = getOrCreateHandle(treeId)
            val state = loadReadableState(handle) ?: return@withContext emptyList()
            if (state.deleted || limit == 0) return@withContext emptyList()
            val locs = state.eventIndex[streamId]?.toList() ?: return@withContext emptyList()
            if (afterSeq >= locs.size.toLong()) return@withContext emptyList()
            val ch = fileStore.openReadChannel(handle.flogPath) ?: return@withContext emptyList()
            try {
                val out = mutableListOf<StoredEvent>()
                for (i in afterSeq.toInt() until locs.size) {
                    val ev = FlogTailProbe.readEventDirect(ch, streamId, locs[i]) ?: break
                    if (turnId == null || ev.turnId == turnId) {
                        out += ev
                        if (limit != null && out.size >= limit) break
                    }
                }
                out
            } finally {
                runCatching { ch.close() }
            }
        }
    }

    override suspend fun readEvent(treeId: TreeId, streamId: StreamId, seq: Long): StoredEvent? = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(treeId)
        if (seq < 1L || seq > Int.MAX_VALUE.toLong()) return@withContext null
        val handle = getOrCreateHandle(treeId)
        val liveLoc = handle.mutex.withLock {
            if (!handle.isLeased) null
            else handle.state?.takeIf { !it.deleted }?.eventIndex?.get(streamId)?.getOrNull((seq - 1L).toInt())
        }
        val ch = fileStore.openReadChannel(handle.flogPath) ?: return@withContext null
        try {
            if (liveLoc != null) return@withContext FlogTailProbe.readEventDirect(ch, streamId, liveLoc)
            if (handle.isLeased) return@withContext null
            when (val skip = FlogTailProbe.readEventColdSkipList(ch, streamId, seq, engine.requirePublishedOnRead)) {
                is SkipListReadResult.Found -> return@withContext skip.event
                SkipListReadResult.Deleted -> return@withContext null
                SkipListReadResult.Fallback -> Unit
            }
            val cold = scanColdTree(handle) ?: return@withContext null
            if (cold.deleted) return@withContext null
            val loc = cold.eventIndex[streamId]?.getOrNull((seq - 1L).toInt()) ?: return@withContext null
            FlogTailProbe.readEventDirect(ch, streamId, loc)
        } finally {
            runCatching { ch.close() }
        }
    }

    override suspend fun listSessions(query: SessionQuery): SessionPage = withContext(ioDispatcher) {
        ensureOpen()
        catalog.listSessions(query)
    }

    override suspend fun getSummary(sessionId: SessionId, includeDeleted: Boolean): SessionSummaryRecord? =
        withContext(ioDispatcher) {
            ensureOpen()
            catalog.getSummary(sessionId, includeDeleted)
        }

    override suspend fun commit(treeId: TreeId, change: SessionChange): CommitResult = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(treeId)
        val isHost = treeId == TreeId.HOST
        if (!isHost) catalog.ensureInitialized()
        val handle = getOrCreateHandle(treeId)
        val patch = change.summaryPatch
        val hasPatch = !isHost && patch != null
        val mutatesAlias = !isHost && patch != null && patchTouchesAlias(patch)
        val createsSessions = !isHost && patch != null && patchCreatesSessions(patch)
        val body: suspend () -> CommitResult = {
            val sessionIds = if (hasPatch) catalog.snapshotSessionIds(reconcile = createsSessions) else emptySet()
            val aliases = if (hasPatch) catalog.snapshotActiveAliases(reconcile = mutatesAlias) else emptyMap()
            val result = engine.commit(handle, change, { it in sessionIds }, { aliases[it] })
            if (result is CommitResult.Committed && !isHost) {
                handle.state?.summaries?.values?.let { catalog.upsertTreeSummaries(treeId, it) }
                if (createsSessions) catalog.bumpNonDirectSessionStamp()
            }
            result
        }
        if (mutatesAlias) withNamespaceLock(onBusy = { CommitResult.StoreBusy }, block = body) else body()
    }

    override suspend fun receipt(treeId: TreeId, operationId: OperationId): OperationReceipt? = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(treeId)
        loadReadableState(getOrCreateHandle(treeId))?.receipts?.get(operationId)
    }

    override suspend fun stageObjectChunk(
        treeId: TreeId,
        authority: WriteAuthority,
        streamId: StreamId,
        objectId: ObjectId,
        chunkIndex: Int,
        data: ByteArray,
    ): StageChunkResult = withContext(ioDispatcher) {
        ensureOpen()
        FlogPaths.validateTreeId(treeId)
        engine.stageObjectChunk(getOrCreateHandle(treeId), authority, streamId, objectId, chunkIndex, data)
    }

    override suspend fun readObject(treeId: TreeId, streamId: StreamId, objectId: ObjectId): ByteArray? =
        withContext(ioDispatcher) {
            ensureOpen()
            FlogPaths.validateTreeId(treeId)
            val handle = getOrCreateHandle(treeId)
            val state = loadReadableState(handle) ?: return@withContext null
            if (state.deleted) return@withContext null
            val manifest = state.publishedObjects[FlogObjectKey(streamId, objectId)] ?: return@withContext null
            val ch = fileStore.openReadChannel(handle.flogPath) ?: return@withContext null
            try {
                FlogTailProbe.readObjectBytes(ch, manifest)
            } finally {
                runCatching { ch.close() }
            }
        }

    override suspend fun listPendingWork(treeId: TreeId, targetStreamId: StreamId?): List<WorkItem> =
        withContext(ioDispatcher) {
            ensureOpen()
            FlogPaths.validateTreeId(treeId)
            val state = loadReadableState(getOrCreateHandle(treeId)) ?: return@withContext emptyList()
            if (state.deleted) return@withContext emptyList()
            state.workItems.values.filter { it.status in PENDING_WORK_STATUSES && (targetStreamId == null || it.targetStreamId == targetStreamId) }
        }

    override suspend fun deleteTree(treeId: TreeId, authority: WriteAuthority?, deletedAtEpochMillis: Long): DeleteTreeResult =
        withContext(ioDispatcher) {
            ensureOpen()
            FlogPaths.validateTreeId(treeId)
            val handle = getOrCreateHandle(treeId)
            val result = engine.deleteTree(handle, authority, deletedAtEpochMillis)
            if (result is DeleteTreeResult.Deleted && treeId != TreeId.HOST) {
                handle.state?.summaries?.values?.let { catalog.upsertTreeSummaries(treeId, it) }
            }
            result
        }

    /** Drains ONLY this store's active trees, flushes disposable catalog, and releases ONLY this store's OS locks. */
    suspend fun prepareForBackground() = withContext(ioDispatcher) {
        val current = registryMutex.withLock { handles.values.toList() }
        current.forEach { engine.quiesceHandle(it) }
        runCatching { catalog.flushCache() }
        fileStore.quiesceForSuspension(ownerId)
    }

    /** Waits for any async cold catalog rebuild to finish and write `cache/catalog.bin`. */
    suspend fun awaitCatalogReady() = withContext(ioDispatcher) {
        ensureOpen()
        catalog.awaitReady()
    }

    /** Atomically persists the current in-memory catalog snapshot to `cache/catalog.bin`. */
    suspend fun flushCatalogCache() = withContext(ioDispatcher) {
        ensureOpen()
        catalog.flushCache()
    }

    override suspend fun close() = withContext(ioDispatcher) {
        val alreadyClosed = registryMutex.withLock { if (closed) true else { closed = true; false } }
        if (alreadyClosed) return@withContext
        registryMutex.withLock { handles.values.toList() }.forEach { engine.quiesceHandle(it) }
        runCatching { catalog.flushCache() }
        catalog.close()
    }

    private suspend fun ensureOpen() {
        check(!registryMutex.withLock { closed }) { "SessionStore is closed." }
    }

    private suspend fun getOrCreateHandle(treeId: TreeId): FlogTreeHandle = registryMutex.withLock {
        handles.getOrPut(treeId) {
            FlogTreeHandle(treeId, FlogPaths.lockPath(profileRoot, treeId), FlogPaths.flogPath(profileRoot, treeId))
        }
    }

    private suspend fun loadReadableState(handle: FlogTreeHandle): FlogTreeState? {
        val live = handle.mutex.withLock { if (handle.isLeased) handle.state else null }
        return live ?: scanColdTree(handle)
    }

    private fun scanColdTree(handle: FlogTreeHandle): FlogTreeState? {
        val ch = fileStore.openReadChannel(handle.flogPath) ?: return null
        return try {
            (FlogRecovery.scanForReader(ch, handle.treeId, engine.requirePublishedOnRead) as? RecoveryResult.Ok)?.state
        } finally {
            runCatching { ch.close() }
        }
    }

    private fun patchTouchesAlias(patch: SummaryPatch): Boolean =
        patch.alias != null || patch.createdSessions.any { it.alias != null } || patch.additionalPatches.any(::patchTouchesAlias)

    private fun patchCreatesSessions(patch: SummaryPatch): Boolean =
        patch.createdSessions.isNotEmpty() || patch.additionalPatches.any(::patchCreatesSessions)

    private inner class FlogTreeLease(private val handle: FlogTreeHandle, override val epoch: Long) : TreeLease {
        override val treeId: TreeId = handle.treeId
        override suspend fun release() = withContext(ioDispatcher) { engine.releaseLease(handle, epoch) }
    }

    private suspend fun <T> withNamespaceLock(onBusy: () -> T, block: suspend () -> T): T = namespaceMutex.withLock {
        val lockPath = FlogPaths.namespaceLockPath(profileRoot)
        FlogPaths.parentOf(lockPath)?.let { fileStore.mkdirs(it, syncNewParents = true) }
        val lock = acquireNamespaceLock(lockPath) ?: return@withLock onBusy()
        try {
            block()
        } finally {
            runCatching { lock.close() }
        }
    }

    private suspend fun acquireNamespaceLock(lockPath: String): OwnerLockHandle? {
        repeat(NAMESPACE_LOCK_ATTEMPTS) { attempt ->
            fileStore.tryAcquireLock(lockPath, ownerId)?.let { return it }
            if (attempt + 1 < NAMESPACE_LOCK_ATTEMPTS) delay(GENESIS_LOCK_DELAY_MS)
        }
        return fileStore.tryAcquireLock(lockPath, ownerId)
    }

    private companion object {
        val STORE_OWNER_SEQ = AtomicLong(0L)
        const val GENESIS_LOCK_ATTEMPTS = 40
        const val NAMESPACE_LOCK_ATTEMPTS = 200
        const val GENESIS_LOCK_DELAY_MS = 5L
    }
}
