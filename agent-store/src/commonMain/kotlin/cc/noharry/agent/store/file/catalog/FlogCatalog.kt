package cc.noharry.agent.store.file.catalog

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.SessionPage
import cc.noharry.agent.store.SessionQuery
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogRecovery
import cc.noharry.agent.store.file.engine.FlogTailProbe
import cc.noharry.agent.store.file.engine.RecoveryResult
import cc.noharry.agent.store.file.engine.TailProbeResult
import cc.noharry.agent.store.file.platform.FileFingerprint
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.FlogPaths
import cc.noharry.agent.store.file.platform.PlatformFileStore
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * 100% disposable session listing cache (`cache/catalog.bin`) with authoritative `(sizeBytes, mtime)`
 * fingerprint reconciliation against `trees/` and unconditional exclusion of reserved [TreeId.HOST].
 */
internal class FlogCatalog(
    private val profileRoot: String,
    private val fileStore: PlatformFileStore,
    private val config: FlogConfig,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val bySession = linkedMapOf<SessionId, SessionSummaryRecord>()
    private val activeAliases = linkedMapOf<String, SessionId>()
    private val sessionsByTree = linkedMapOf<TreeId, MutableSet<SessionId>>()
    private val treeFingerprints = linkedMapOf<TreeId, FileFingerprint>()
    private var ready: Boolean = false
    private var dirty: Boolean = false
    private var initialized: Boolean = false
    private var rebuildJob: Job? = null
    private var lastNonDirectStamp: ByteArray? = null

    private val requirePublished: Boolean get() = config.defaultDurability != DurabilityMode.NO_SYNC

    suspend fun ensureInitialized() {
        mutex.withLock {
            if (initialized) return
            initialized = true
            lastNonDirectStamp = readNonDirectStamp()
            if (config.enableCatalogCache && loadCatalogFileLocked()) {
                ready = true
                reconcileWithDiskLocked()
                return
            }
            val files = discoverTreeFiles()
            if (files.isEmpty()) {
                ready = true
                return
            }
            startBackgroundRebuildLocked(files)
        }
    }

    suspend fun listSessions(query: SessionQuery): SessionPage {
        ensureInitialized()
        return mutex.withLock {
            if (ready) reconcileWithDiskLocked()
            val cursorKey = query.cursor?.let(::decodeCatalogCursor)
            val filtered = bySession.values
                .filter { matchesCatalogQuery(it, query) }
                .sortedWith(catalogComparator(query.pinnedFirst))
                .filter { cursorKey == null || compareCatalogCursor(it, cursorKey, query.pinnedFirst) > 0 }
            val pageItems = filtered.take(query.limit)
            val nextCursor = if (filtered.size > query.limit) encodeCatalogCursor(pageItems.last()) else null
            SessionPage(items = pageItems, nextCursor = nextCursor, partial = !ready)
        }
    }

    suspend fun getSummary(sessionId: SessionId, includeDeleted: Boolean): SessionSummaryRecord? {
        if (sessionId.value == TreeId.HOST.value) return null
        ensureInitialized()
        return mutex.withLock {
            val cached = bySession[sessionId]
            if (cached != null) {
                reconcileSingleTreeLocked(cached.treeId)
                return@withLock bySession[sessionId]?.takeIf { includeDeleted || !it.deleted }
            }
            val directTree = runCatching { TreeId(sessionId.value).also(FlogPaths::validateTreeId) }
                .getOrNull()?.takeIf { it != TreeId.HOST }
            if (directTree != null && reconcileSingleTreeLocked(directTree)) {
                return@withLock bySession[sessionId]?.takeIf { includeDeleted || !it.deleted }
            }
            if (ready) reconcileWithDiskLocked()
            bySession[sessionId]?.takeIf { includeDeleted || !it.deleted }
        }
    }

    suspend fun upsertTreeSummaries(treeId: TreeId, summaries: Collection<SessionSummaryRecord>) {
        if (treeId == TreeId.HOST) return
        val fp = fileStore.statFile(FlogPaths.flogPath(profileRoot, treeId))
        mutex.withLock {
            replaceTreeLocked(treeId, summaries.filter { it.treeId == treeId }, fp)
            dirty = true
        }
    }

    suspend fun hasSession(sessionId: SessionId): Boolean {
        if (sessionId.value == TreeId.HOST.value) return false
        ensureInitialized()
        return mutex.withLock {
            if (sessionId in bySession) {
                reconcileSingleTreeLocked(bySession.getValue(sessionId).treeId)
                return@withLock sessionId in bySession
            }
            val directTree = runCatching { TreeId(sessionId.value).also(FlogPaths::validateTreeId) }
                .getOrNull()?.takeIf { it != TreeId.HOST }
            if (directTree != null && reconcileSingleTreeLocked(directTree)) {
                return@withLock sessionId in bySession
            }
            if (ready && needsNonDirectReconcileLocked()) {
                reconcileWithDiskLocked()
                lastNonDirectStamp = readNonDirectStamp()
            }
            sessionId in bySession
        }
    }

    /** Bumps a disposable 16-byte stamp in `cache/` whenever a non-direct root or child session is persisted. */
    suspend fun bumpNonDirectSessionStamp() {
        val bytes = Random.Default.nextBytes(16)
        val cacheDir = FlogPaths.cacheDir(profileRoot)
        runCatching {
            fileStore.mkdirs(cacheDir, syncNewParents = false)
            fileStore.atomicWriteFile(cacheDir, NON_DIRECT_STAMP_FILE, bytes)
        }
        mutex.withLock { lastNonDirectStamp = bytes }
    }

    suspend fun activeAliasHolder(alias: String): SessionId? {
        awaitReady()
        return mutex.withLock {
            reconcileWithDiskLocked()
            activeAliases[alias]
        }
    }

    suspend fun snapshotSessionIds(reconcile: Boolean = false): Set<SessionId> {
        if (reconcile) awaitReady()
        return mutex.withLock {
            if (reconcile) reconcileWithDiskLocked()
            bySession.keys.toHashSet()
        }
    }

    suspend fun snapshotActiveAliases(reconcile: Boolean = false): Map<String, SessionId> {
        if (reconcile) awaitReady()
        return mutex.withLock {
            if (reconcile) reconcileWithDiskLocked()
            HashMap(activeAliases)
        }
    }

    suspend fun awaitReady() {
        ensureInitialized()
        val job = mutex.withLock { rebuildJob }
        job?.join()
    }

    suspend fun flushCache() {
        if (!config.enableCatalogCache) return
        val (records, fps) = mutex.withLock {
            if (!ready) return
            dirty = false
            bySession.values.toList() to LinkedHashMap(treeFingerprints)
        }
        writeCatalogBytes(records, fps)
    }

    suspend fun close() {
        val job = mutex.withLock { rebuildJob }
        job?.cancel()
        scope.cancel()
    }

    private fun startBackgroundRebuildLocked(files: List<Pair<TreeId, String>>) {
        ready = false
        rebuildJob = scope.launch {
            val batch = ArrayList<Triple<TreeId, List<SessionSummaryRecord>, FileFingerprint?>>(REBUILD_BATCH_SIZE)
            for (idx in files.indices) {
                if (!isActive) return@launch
                val (treeId, path) = files[idx]
                val fp = fileStore.statFile(path) ?: continue
                val probed = probeOneTree(treeId, path)
                batch += Triple(treeId, probed, fp)
                if ((idx + 1) % REBUILD_BATCH_SIZE == 0) {
                    mutex.withLock { mergeRebuiltBatchLocked(batch) }
                    batch.clear()
                    yield()
                }
            }
            val (finalRecords, finalFps) = mutex.withLock {
                if (batch.isNotEmpty()) mergeRebuiltBatchLocked(batch)
                ready = true
                dirty = false
                bySession.values.toList() to LinkedHashMap(treeFingerprints)
            }
            if (config.enableCatalogCache && isActive) {
                runCatching { writeCatalogBytes(finalRecords, finalFps) }
            }
        }
    }

    private fun mergeRebuiltBatchLocked(batch: List<Triple<TreeId, List<SessionSummaryRecord>, FileFingerprint?>>) {
        for ((treeId, probed, fp) in batch) {
            if (treeId == TreeId.HOST) continue
            val currentMaxRev = sessionsByTree[treeId]?.mapNotNull { bySession[it]?.treeRevision }?.maxOrNull() ?: -1L
            val probedMaxRev = probed.maxOfOrNull { it.treeRevision } ?: -1L
            if (probed.isNotEmpty() && probedMaxRev >= currentMaxRev) {
                replaceTreeLocked(treeId, probed, fp)
            } else if (fp != null && treeId !in treeFingerprints) {
                treeFingerprints[treeId] = fp
            }
        }
    }

    /** Reconciles in-memory catalog against authoritative `trees/` directory scan + `(sizeBytes, mtime)` fingerprints. */
    private fun reconcileWithDiskLocked() {
        val discovered = discoverTreeFiles()
        val liveTrees = HashSet<TreeId>(discovered.size * 2)
        var changed = false
        for ((treeId, path) in discovered) {
            val diskFp = fileStore.statFile(path) ?: continue
            liveTrees += treeId
            if (treeFingerprints[treeId] == diskFp) continue
            val probed = probeOneTree(treeId, path)
            if (probed.isNotEmpty()) {
                replaceTreeLocked(treeId, probed, diskFp)
                changed = true
            }
        }
        val staleTrees = (treeFingerprints.keys + sessionsByTree.keys).filter { it !in liveTrees }
        for (stale in staleTrees) {
            evictTreeLocked(stale)
            changed = true
        }
        if (changed) dirty = true
    }

    private fun reconcileSingleTreeLocked(treeId: TreeId): Boolean {
        if (treeId == TreeId.HOST) return false
        val path = FlogPaths.flogPath(profileRoot, treeId)
        val diskFp = fileStore.statFile(path)
        if (diskFp == null) {
            if (treeId in treeFingerprints || treeId in sessionsByTree) {
                evictTreeLocked(treeId)
                dirty = true
            }
            return false
        }
        if (treeFingerprints[treeId] == diskFp) return treeId in sessionsByTree
        val probed = probeOneTree(treeId, path)
        if (probed.isEmpty()) return false
        replaceTreeLocked(treeId, probed, diskFp)
        dirty = true
        return true
    }

    private fun probeOneTree(treeId: TreeId, path: String): List<SessionSummaryRecord> {
        val ch = fileStore.openReadChannel(path) ?: return emptyList()
        return try {
            when (val probe = FlogTailProbe.probeTailSummaries(ch, treeId, requirePublished)) {
                is TailProbeResult.Summaries -> probe.summaries
                is TailProbeResult.Corrupt -> emptyList()
                TailProbeResult.NeedFullScan -> when (val full = FlogRecovery.scanForReader(ch, treeId, requirePublished)) {
                    is RecoveryResult.Ok -> full.state.summaries.values.toList()
                    is RecoveryResult.Corrupt -> emptyList()
                }
            }
        } finally {
            runCatching { ch.close() }
        }
    }

    /** Discovers user tree files strictly under `trees/<bucket>/<treeId>.flog` — NEVER `host/events.flog`. */
    private fun discoverTreeFiles(): List<Pair<TreeId, String>> {
        val result = mutableListOf<Pair<TreeId, String>>()
        val treesDir = FlogPaths.treesDir(profileRoot)
        for (bucket in fileStore.listNames(treesDir).sorted()) {
            val bucketPath = FlogPaths.join(treesDir, bucket)
            for (name in fileStore.listNames(bucketPath).sorted()) {
                if (!name.endsWith(".flog")) continue
                val id = name.removeSuffix(".flog")
                if (id.isNotBlank() && id != TreeId.HOST.value) {
                    result += TreeId(id) to FlogPaths.join(bucketPath, name)
                }
            }
        }
        return result
    }

    private fun replaceTreeLocked(treeId: TreeId, records: Collection<SessionSummaryRecord>, fp: FileFingerprint?) {
        if (treeId == TreeId.HOST) return
        evictTreeLocked(treeId)
        val ids = linkedSetOf<SessionId>()
        for (rec in records) {
            if (rec.treeId == TreeId.HOST) continue
            upsertOneLocked(rec)
            ids += rec.sessionId
        }
        if (ids.isNotEmpty()) sessionsByTree[treeId] = ids
        if (fp != null) treeFingerprints[treeId] = fp
    }

    private fun evictTreeLocked(treeId: TreeId) {
        treeFingerprints.remove(treeId)
        val oldIds = sessionsByTree.remove(treeId) ?: return
        for (sid in oldIds) {
            val prev = bySession.remove(sid)
            val alias = prev?.alias
            if (alias != null && activeAliases[alias] == sid) activeAliases.remove(alias)
        }
    }

    private fun upsertOneLocked(rec: SessionSummaryRecord) {
        val priorAlias = bySession[rec.sessionId]?.alias
        if (priorAlias != null && activeAliases[priorAlias] == rec.sessionId) {
            activeAliases.remove(priorAlias)
        }
        bySession[rec.sessionId] = rec
        sessionsByTree.getOrPut(rec.treeId) { linkedSetOf() } += rec.sessionId
        val newAlias = rec.alias
        if (!rec.deleted && newAlias != null) activeAliases[newAlias] = rec.sessionId
    }

    private fun loadCatalogFileLocked(): Boolean {
        val ch = fileStore.openReadChannel(FlogPaths.catalogPath(profileRoot)) ?: return false
        return try {
            val size = ch.size()
            if (size < 18L || size > FlogCatalogCodec.MAX_CATALOG_BYTES) return false
            val bytes = FlogRecovery.readExact(ch, 0L, size.toInt()) ?: return false
            val decoded = FlogCatalogCodec.decode(bytes) ?: return false
            decoded.records.forEach(::upsertOneLocked)
            treeFingerprints.putAll(decoded.fingerprints)
            true
        } finally {
            runCatching { ch.close() }
        }
    }

    private fun writeCatalogBytes(records: List<SessionSummaryRecord>, fps: Map<TreeId, FileFingerprint>) {
        val bytes = FlogCatalogCodec.encode(records, fps)
        val cacheDir = FlogPaths.cacheDir(profileRoot)
        fileStore.mkdirs(cacheDir, syncNewParents = false)
        fileStore.atomicWriteFile(cacheDir, "catalog.bin", bytes)
    }

    private fun needsNonDirectReconcileLocked(): Boolean {
        if (sessionsByTree.size <= FULL_SCAN_FAST_THRESHOLD) return true
        val diskStamp = readNonDirectStamp()
        val prev = lastNonDirectStamp
        return when {
            diskStamp == null && prev == null -> false
            diskStamp == null || prev == null -> true
            else -> !diskStamp.contentEquals(prev)
        }
    }

    private fun readNonDirectStamp(): ByteArray? {
        val path = FlogPaths.join(FlogPaths.cacheDir(profileRoot), NON_DIRECT_STAMP_FILE)
        val ch = fileStore.openReadChannel(path) ?: return null
        return try {
            val sz = ch.size()
            if (sz <= 0L || sz > 64L) null else FlogRecovery.readExact(ch, 0L, sz.toInt())
        } finally {
            runCatching { ch.close() }
        }
    }

    companion object {
        private const val REBUILD_BATCH_SIZE: Int = 64
        private const val FULL_SCAN_FAST_THRESHOLD: Int = 256
        private const val NON_DIRECT_STAMP_FILE: String = "session-index.stamp"
    }
}
