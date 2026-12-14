package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.PlatformReentrantLock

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

    private val lock = PlatformReentrantLock()
    private val targetPath: String = joinStorePath(rootDir, fileName)
    private var loaded: Boolean = false
    private var document: PersistedTaskDocument = PersistedTaskDocument()

    /** Forces a fresh load from disk (cleaning up any stale temp files left by a prior crash). */
    fun reload() {
        lock.withLock {
            loadFromDiskLocked()
        }
    }

    override suspend fun save(state: McpTaskState) {
        lock.withLock {
            ensureLoadedLocked()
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
        lock.withLock {
            ensureLoadedLocked()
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
        ensureLoadedLocked()
        document.entries[TaskStorageKey(serverId, taskId)]?.record
    }

    override suspend fun list(serverId: String?): List<McpTaskState> =
        listRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listRecords(serverId: String?): List<McpTaskRecord> = lock.withLock {
        ensureLoadedLocked()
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
        ensureLoadedLocked()
        document.entries.values
            .asSequence()
            .map(PersistedTaskEntry::record)
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .filterNot { it.state.isTerminal }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun delete(serverId: String, taskId: String): Boolean = lock.withLock {
        ensureLoadedLocked()
        val key = TaskStorageKey(serverId, taskId)
        if (key !in document.entries) return@withLock false
        commitEntriesLocked { next -> next.remove(key) }
        true
    }

    override suspend fun pruneTerminal(olderThanEpochMillis: Long): Int = lock.withLock {
        ensureLoadedLocked()
        val toRemove = document.entries.entries
            .filter { (_, entry) ->
                val state = entry.record.state
                state.isTerminal && state.descriptor.lastUpdatedAtMillis < olderThanEpochMillis
            }
            .map { it.key }
        if (toRemove.isEmpty()) return@withLock 0
        commitEntriesLocked { next -> toRemove.forEach(next::remove) }
        toRemove.size
    }

    override suspend fun pruneExpired(nowEpochMillis: Long): Int = lock.withLock {
        ensureLoadedLocked()
        val toRemove = document.entries.entries
            .filter { (_, entry) -> entry.record.state.descriptor.isExpiredAt(nowEpochMillis) }
            .map { it.key }
        if (toRemove.isEmpty()) return@withLock 0
        commitEntriesLocked { next -> toRemove.forEach(next::remove) }
        toRemove.size
    }

    private fun ensureLoadedLocked() {
        if (!loaded) {
            loadFromDiskLocked()
        }
    }

    private fun loadFromDiskLocked() {
        cleanupStaleTempFilesLocked()
        val bytes = try {
            DurableFileOps.readBytesOrNull(targetPath)
        } catch (error: Exception) {
            onCorruption?.invoke(error)
            null
        }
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
        DurableFileOps.writeAtomically(rootDir, fileName, encoded)
        document = candidate
    }

    private fun cleanupStaleTempFilesLocked() {
        val names = try {
            DurableFileOps.listFileNames(rootDir)
        } catch (_: Exception) {
            return
        }
        for (name in names) {
            if (isStaleTempFile(name, fileName)) {
                runCatching { DurableFileOps.deleteIfExists(joinStorePath(rootDir, name)) }
            }
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME: String = "mcp-tasks.json"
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
