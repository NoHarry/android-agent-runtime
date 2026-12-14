package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.platform.PlatformStoreLocks
import cc.noharry.agent.platform.StoreLock

/**
 * Crash-safe, multiplatform durable [McpTaskStore] persisting task snapshots atomically to
 * `<rootDir>/<fileName>` (default `mcp-tasks.json`) via [DurableFileOps.writeAtomically]
 * (write temp -> fsync -> atomic rename -> directory fsync).
 *
 * Survives process death and restart cleanly across JVM, Android, and iOS, cleans up orphaned
 * temp files safely, tolerates corrupt store files or entries without crashing, and preserves
 * unknown JSON fields across read-modify-write cycles.
 */
class FileMcpTaskStore(
    val rootDir: String,
    val fileName: String = DEFAULT_FILE_NAME,
    private val onCorruption: ((Throwable) -> Unit)? = null,
) : McpTaskStore {
    init {
        require(rootDir.isNotBlank()) { "rootDir must not be blank." }
        require(fileName.isNotBlank() && '/' !in fileName && '\\' !in fileName) {
            "fileName must be a single path segment: '$fileName'."
        }
    }

    internal val canonicalPath: String = canonicalizeStorePath(rootDir, fileName)
    private val canonicalRootDir: String = parentDirectoryOfPath(canonicalPath)
    private val canonicalFileName: String = fileNameOfPath(canonicalPath, fileName)
    internal val lockFilePath: String = "$canonicalPath.lock"
    private val lock: PlatformReentrantLock = lockForCanonicalPath(canonicalPath)
    private var loaded: Boolean = false
    private var document: PersistedTaskDocument = PersistedTaskDocument()
    internal var readFileBytesForTest: ((String) -> ByteArray?)? = null
    internal var lockAcquireTimeoutMillisForTest: Long = DEFAULT_LOCK_ACQUIRE_TIMEOUT_MILLIS

    /** Forces a fresh load from disk (cleaning up any stale temp files left by a prior crash). */
    fun reload() {
        withMutationLock {
            loadFromDiskLocked(cleanStaleTempFiles = true, holdsCrossProcessLock = true)
        }
    }

    override suspend fun save(state: McpTaskState) {
        withMutationLock {
            loadFromDiskLocked(holdsCrossProcessLock = true)
            val key = TaskStorageKey(state.descriptor.serverId, state.descriptor.taskId)
            val previous = document.entries[key]
            val mergedRecord = McpTaskRecord(
                state = state,
                metadata = previous?.record?.metadata ?: McpTaskMetadata(),
            )
            val updatedEntry = PersistedTaskEntry(
                record = mergedRecord,
                unknownEntryFields = previous?.unknownEntryFields.orEmpty(),
                unknownDescriptorFields = previous?.unknownDescriptorFields.orEmpty(),
            )
            commitEntriesLocked { next -> next[key] = updatedEntry }
        }
    }

    override suspend fun saveRecord(record: McpTaskRecord) {
        withMutationLock {
            loadFromDiskLocked(holdsCrossProcessLock = true)
            val key = TaskStorageKey(record.state.descriptor.serverId, record.state.descriptor.taskId)
            val previous = document.entries[key]
            val mergedMetadata = mergeMetadataExtras(previous?.record?.metadata, record.metadata)
            val updatedEntry = PersistedTaskEntry(
                record = record.copy(metadata = mergedMetadata),
                unknownEntryFields = previous?.unknownEntryFields.orEmpty(),
                unknownDescriptorFields = previous?.unknownDescriptorFields.orEmpty(),
            )
            commitEntriesLocked { next -> next[key] = updatedEntry }
        }
    }

    override suspend fun get(serverId: String, taskId: String): McpTaskState? =
        getRecord(serverId, taskId)?.state

    override suspend fun getRecord(serverId: String, taskId: String): McpTaskRecord? = lock.withLock {
        loadFromDiskLocked()
        document.entries[TaskStorageKey(serverId, taskId)]?.record
    }

    override suspend fun list(serverId: String?): List<McpTaskState> =
        listRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listRecords(serverId: String?): List<McpTaskRecord> = lock.withLock {
        loadFromDiskLocked()
        document.entries.values
            .asSequence()
            .map(PersistedTaskEntry::record)
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun listPending(serverId: String?): List<McpTaskState> =
        listPendingRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listPendingRecords(serverId: String?): List<McpTaskRecord> = lock.withLock {
        loadFromDiskLocked()
        document.entries.values
            .asSequence()
            .map(PersistedTaskEntry::record)
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .filterNot { it.state.isTerminal }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun delete(serverId: String, taskId: String): Boolean = withMutationLock {
        loadFromDiskLocked(holdsCrossProcessLock = true)
        val key = TaskStorageKey(serverId, taskId)
        if (key !in document.entries) return@withMutationLock false
        commitEntriesLocked { next -> next.remove(key) }
        true
    }

    override suspend fun pruneTerminal(olderThanEpochMillis: Long): Int = withMutationLock {
        loadFromDiskLocked(holdsCrossProcessLock = true)
        val toRemove = document.entries.entries
            .filter { (_, entry) ->
                val state = entry.record.state
                state.isTerminal && state.descriptor.lastUpdatedAtMillis < olderThanEpochMillis
            }
            .map { it.key }
        if (toRemove.isEmpty()) return@withMutationLock 0
        commitEntriesLocked { next -> toRemove.forEach(next::remove) }
        toRemove.size
    }

    override suspend fun pruneExpired(nowEpochMillis: Long): Int = withMutationLock {
        loadFromDiskLocked(holdsCrossProcessLock = true)
        val toRemove = document.entries.entries
            .filter { (_, entry) -> entry.record.state.descriptor.isExpiredAt(nowEpochMillis) }
            .map { it.key }
        if (toRemove.isEmpty()) return@withMutationLock 0
        commitEntriesLocked { next -> toRemove.forEach(next::remove) }
        toRemove.size
    }

    private inline fun <T> withMutationLock(block: () -> T): T = lock.withLock {
        val fileLock = acquireCrossProcessLock()
        try {
            block()
        } finally {
            runCatching { fileLock.close() }
        }
    }

    private fun acquireCrossProcessLock(): StoreLock {
        val timeoutMillis = lockAcquireTimeoutMillisForTest
        val deadline = PlatformClock.monotonicMillis() + timeoutMillis
        var backoffMillis = INITIAL_LOCK_BACKOFF_MILLIS
        while (true) {
            PlatformStoreLocks.tryAcquire(lockFilePath)?.let { return it }
            val remaining = deadline - PlatformClock.monotonicMillis()
            if (remaining <= 0L) {
                throw IllegalStateException(
                    "Timed out acquiring MCP task store lock '$lockFilePath' after ${timeoutMillis}ms.",
                )
            }
            sleepTaskStoreLockBackoffMillis(minOf(backoffMillis, remaining))
            backoffMillis = (backoffMillis * 2L).coerceAtMost(MAX_LOCK_BACKOFF_MILLIS)
        }
    }

    private fun loadFromDiskLocked(
        cleanStaleTempFiles: Boolean = !loaded,
        holdsCrossProcessLock: Boolean = false,
    ) {
        if (cleanStaleTempFiles) {
            cleanupStaleTempFilesLocked(holdsCrossProcessLock)
        }
        val reader = readFileBytesForTest ?: DurableFileOps::readBytesOrNull
        val bytes = reader(canonicalPath)
        document = if (bytes == null) {
            PersistedTaskDocument()
        } else {
            McpTaskStoreCodec.decode(bytes, onCorruption)
        }
        loaded = true
    }

    private fun commitEntriesLocked(mutate: (LinkedHashMap<TaskStorageKey, PersistedTaskEntry>) -> Unit) {
        val nextEntries = LinkedHashMap(document.entries)
        mutate(nextEntries)
        val candidate = document.copy(entries = nextEntries)
        val encoded = McpTaskStoreCodec.encode(candidate)
        DurableFileOps.writeAtomically(canonicalRootDir, canonicalFileName, encoded)
        document = candidate
    }

    private fun cleanupStaleTempFilesLocked(holdsCrossProcessLock: Boolean) {
        val names = try {
            DurableFileOps.listFileNames(canonicalRootDir)
        } catch (_: Exception) {
            return
        }
        val stale = names.filter { isStaleTempFile(it, canonicalFileName) }
        if (stale.isEmpty()) return
        if (holdsCrossProcessLock) {
            deleteStaleTempFiles(stale)
            return
        }
        val advisory = runCatching { PlatformStoreLocks.tryAcquire(lockFilePath) }.getOrNull() ?: return
        try {
            deleteStaleTempFiles(stale)
        } finally {
            runCatching { advisory.close() }
        }
    }

    private fun deleteStaleTempFiles(staleNames: List<String>) {
        for (name in staleNames) {
            runCatching { DurableFileOps.deleteIfExists(joinStorePath(canonicalRootDir, name)) }
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME: String = "mcp-tasks.json"
        private const val DEFAULT_LOCK_ACQUIRE_TIMEOUT_MILLIS = 10_000L
        private const val INITIAL_LOCK_BACKOFF_MILLIS = 5L
        private const val MAX_LOCK_BACKOFF_MILLIS = 25L
        private val registryLock = PlatformReentrantLock()
        private val pathLocks = mutableMapOf<String, PlatformReentrantLock>()

        internal fun lockForCanonicalPath(canonicalPath: String): PlatformReentrantLock = registryLock.withLock {
            pathLocks.getOrPut(canonicalPath) { PlatformReentrantLock() }
        }
    }
}

private fun mergeMetadataExtras(previous: McpTaskMetadata?, incoming: McpTaskMetadata): McpTaskMetadata {
    if (previous == null || previous.extra.isEmpty()) return incoming
    val merged = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
    merged.putAll(previous.extra)
    merged.putAll(incoming.extra)
    return incoming.copy(extra = kotlinx.serialization.json.JsonObject(merged))
}

private fun isStaleTempFile(name: String, fileName: String): Boolean {
    if (!name.endsWith(".tmp")) return false
    return name == "$fileName.tmp" ||
        name == ".$fileName.tmp" ||
        name.startsWith(".$fileName.") ||
        name.startsWith("$fileName.")
}

private fun joinStorePath(rootDir: String, child: String): String {
    val clean = rootDir.trimEnd('/', '\\')
    return if (clean.isEmpty()) "/$child" else "$clean/$child"
}

private fun parentDirectoryOfPath(path: String): String {
    val lastSep = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    return when {
        lastSep < 0 -> "."
        lastSep == 0 -> "/"
        else -> path.substring(0, lastSep)
    }
}

private fun fileNameOfPath(path: String, fallback: String): String {
    val lastSep = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    val base = if (lastSep >= 0) path.substring(lastSep + 1) else path
    return base.ifBlank { fallback }
}

internal fun canonicalizeStorePath(rootDir: String, fileName: String): String =
    canonicalizeTaskStorePath(joinStorePath(rootDir, fileName))
