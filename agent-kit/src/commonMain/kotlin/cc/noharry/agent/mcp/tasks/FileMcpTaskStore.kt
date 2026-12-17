package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Coroutine-safe, crash-safe multiplatform durable [McpTaskStore] backed by a suspending
 * [McpTaskPersistencePort] (zero `Thread.sleep`, zero blocking lock registries).
 *
 * Preserves unknown JSON fields across read-modify-write cycles and tolerates corrupt snapshots cleanly.
 */
class FileMcpTaskStore(
    val rootDir: String,
    val fileName: String = DEFAULT_FILE_NAME,
    private val onCorruption: ((Throwable) -> Unit)? = null,
    private val persistence: McpTaskPersistencePort = defaultMcpTaskPersistencePort(rootDir, fileName),
) : McpTaskStore {
    constructor(
        persistence: McpTaskPersistencePort = InMemoryMcpTaskPersistencePort(),
        onCorruption: ((Throwable) -> Unit)? = null,
    ) : this(rootDir = "memory", fileName = DEFAULT_FILE_NAME, onCorruption = onCorruption, persistence = persistence)

    init {
        require(rootDir.isNotBlank()) { "rootDir must not be blank." }
        require(fileName.isNotBlank() && '/' !in fileName && '\\' !in fileName) {
            "fileName must be a single path segment: '$fileName'."
        }
    }

    internal val canonicalPath: String = canonicalizeTaskStorePath("${rootDir.trimEnd('/', '\\')}/$fileName")
    private val mutex: Mutex = if (persistence is InMemoryMcpTaskPersistencePort) persistence.transactionMutex else mutexForCanonicalPath(canonicalPath)
    private var loaded: Boolean = false
    private var document: PersistedTaskDocument = PersistedTaskDocument()

    /** Forces a fresh reload from [persistence], cleaning up any stale temp files left by a prior crash. */
    suspend fun reload() = mutex.withLock {
        loadFromPersistenceLocked(cleanStaleTempFiles = true)
    }

    override suspend fun save(state: McpTaskState) = mutex.withLock {
        loadFromPersistenceLocked()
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

    override suspend fun saveRecord(record: McpTaskRecord) = mutex.withLock {
        loadFromPersistenceLocked()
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

    override suspend fun get(serverId: String, taskId: String): McpTaskState? =
        getRecord(serverId, taskId)?.state

    override suspend fun getRecord(serverId: String, taskId: String): McpTaskRecord? = mutex.withLock {
        loadFromPersistenceLocked()
        document.entries[TaskStorageKey(serverId, taskId)]?.record
    }

    override suspend fun list(serverId: String?): List<McpTaskState> =
        listRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listRecords(serverId: String?): List<McpTaskRecord> = mutex.withLock {
        loadFromPersistenceLocked()
        document.entries.values
            .asSequence()
            .map(PersistedTaskEntry::record)
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun listPending(serverId: String?): List<McpTaskState> =
        listPendingRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listPendingRecords(serverId: String?): List<McpTaskRecord> = mutex.withLock {
        loadFromPersistenceLocked()
        document.entries.values
            .asSequence()
            .map(PersistedTaskEntry::record)
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .filterNot { it.state.isTerminal }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun delete(serverId: String, taskId: String): Boolean = mutex.withLock {
        loadFromPersistenceLocked()
        val key = TaskStorageKey(serverId, taskId)
        if (key !in document.entries) return@withLock false
        commitEntriesLocked { next -> next.remove(key) }
        true
    }

    override suspend fun pruneTerminal(olderThanEpochMillis: Long): Int = mutex.withLock {
        loadFromPersistenceLocked()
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

    override suspend fun pruneExpired(nowEpochMillis: Long): Int = mutex.withLock {
        loadFromPersistenceLocked()
        val toRemove = document.entries.entries
            .filter { (_, entry) -> entry.record.state.descriptor.isExpiredAt(nowEpochMillis) }
            .map { it.key }
        if (toRemove.isEmpty()) return@withLock 0
        commitEntriesLocked { next -> toRemove.forEach(next::remove) }
        toRemove.size
    }

    private suspend fun loadFromPersistenceLocked(cleanStaleTempFiles: Boolean = !loaded) {
        if (cleanStaleTempFiles) runCatching { persistence.cleanupStaleTempFiles() }
        val bytes = persistence.readBytes()
        document = if (bytes == null) PersistedTaskDocument() else McpTaskStoreCodec.decode(bytes, onCorruption)
        loaded = true
    }

    private suspend fun commitEntriesLocked(mutate: (LinkedHashMap<TaskStorageKey, PersistedTaskEntry>) -> Unit) {
        val nextEntries = LinkedHashMap(document.entries)
        mutate(nextEntries)
        val candidate = document.copy(entries = nextEntries)
        persistence.writeBytesAtomically(McpTaskStoreCodec.encode(candidate))
        document = candidate
    }

    companion object {
        const val DEFAULT_FILE_NAME: String = "mcp-tasks.json"
        private val registryLock = KitReentrantLock()
        private val pathMutexes = LinkedHashMap<String, Mutex>()

        private fun mutexForCanonicalPath(canonicalPath: String): Mutex = registryLock.withLock {
            pathMutexes.getOrPut(canonicalPath) { Mutex() }
        }
    }
}

internal fun isStaleTaskTempFile(name: String, fileName: String): Boolean {
    if (!name.endsWith(".tmp")) return false
    return name == "$fileName.tmp" ||
        name == ".$fileName.tmp" ||
        name.startsWith(".$fileName.") ||
        name.startsWith("$fileName.")
}

private fun mergeMetadataExtras(previous: McpTaskMetadata?, incoming: McpTaskMetadata): McpTaskMetadata {
    if (previous == null || previous.extra.isEmpty()) return incoming
    val merged = linkedMapOf<String, JsonElement>()
    merged.putAll(previous.extra)
    merged.putAll(incoming.extra)
    return incoming.copy(extra = JsonObject(merged))
}
