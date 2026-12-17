package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock

internal data class TaskStorageKey(
    val serverId: String,
    val taskId: String,
)

/**
 * Thread-safe in-memory [McpTaskStore] backed by [KitReentrantLock].
 * Preserves per-task [McpTaskMetadata] when [save] updates an existing task's [McpTaskState].
 */
class InMemoryMcpTaskStore : McpTaskStore {
    private val lock = KitReentrantLock()
    private val records = linkedMapOf<TaskStorageKey, McpTaskRecord>()

    override suspend fun save(state: McpTaskState) {
        lock.withLock {
            val key = TaskStorageKey(state.descriptor.serverId, state.descriptor.taskId)
            val existingMetadata = records[key]?.metadata ?: McpTaskMetadata()
            records[key] = McpTaskRecord(state = state, metadata = existingMetadata)
        }
    }

    override suspend fun saveRecord(record: McpTaskRecord) {
        lock.withLock {
            val key = TaskStorageKey(record.state.descriptor.serverId, record.state.descriptor.taskId)
            records[key] = record
        }
    }

    override suspend fun get(serverId: String, taskId: String): McpTaskState? =
        lock.withLock { records[TaskStorageKey(serverId, taskId)]?.state }

    override suspend fun getRecord(serverId: String, taskId: String): McpTaskRecord? =
        lock.withLock { records[TaskStorageKey(serverId, taskId)] }

    override suspend fun list(serverId: String?): List<McpTaskState> =
        listRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listRecords(serverId: String?): List<McpTaskRecord> = lock.withLock {
        records.values
            .asSequence()
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun listPending(serverId: String?): List<McpTaskState> =
        listPendingRecords(serverId).map(McpTaskRecord::state)

    override suspend fun listPendingRecords(serverId: String?): List<McpTaskRecord> = lock.withLock {
        records.values
            .asSequence()
            .filter { serverId == null || it.state.descriptor.serverId == serverId }
            .filterNot { it.state.isTerminal }
            .sortedWith(TASK_RECORD_COMPARATOR)
            .toList()
    }

    override suspend fun delete(serverId: String, taskId: String): Boolean =
        lock.withLock { records.remove(TaskStorageKey(serverId, taskId)) != null }

    override suspend fun pruneTerminal(olderThanEpochMillis: Long): Int = lock.withLock {
        val toRemove = records.entries
            .filter { (_, record) ->
                record.state.isTerminal && record.state.descriptor.lastUpdatedAtMillis < olderThanEpochMillis
            }
            .map { it.key }
        toRemove.forEach(records::remove)
        toRemove.size
    }

    override suspend fun pruneExpired(nowEpochMillis: Long): Int = lock.withLock {
        val toRemove = records.entries
            .filter { (_, record) -> record.state.descriptor.isExpiredAt(nowEpochMillis) }
            .map { it.key }
        toRemove.forEach(records::remove)
        toRemove.size
    }
}

internal val TASK_RECORD_COMPARATOR: Comparator<McpTaskRecord> = compareBy(
    { it.state.descriptor.createdAtMillis },
    { it.state.descriptor.serverId },
    { it.state.descriptor.taskId },
)
