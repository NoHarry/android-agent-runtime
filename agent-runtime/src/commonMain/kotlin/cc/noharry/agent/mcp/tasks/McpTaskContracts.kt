package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.interaction.McpInputRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Lifecycle status of an asynchronous MCP task (`io.modelcontextprotocol/tasks`). */
enum class McpTaskStatus(val wireValue: String) {
    WORKING("working"),
    INPUT_REQUIRED("input_required"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(value: String?): McpTaskStatus = when (value?.trim()?.lowercase()) {
            "working", "running", "pending", "accepted" -> WORKING
            "input_required", "input-required" -> INPUT_REQUIRED
            "completed", "succeeded", "done" -> COMPLETED
            "failed", "error" -> FAILED
            "cancelled", "canceled" -> CANCELLED
            else -> WORKING
        }

        /** Strictly maps canonical MCP task wire statuses (`working`, `input_required`, `completed`, `failed`, `cancelled`). */
        fun fromWireStrict(value: String?): McpTaskStatus? = when (value?.trim()) {
            WORKING.wireValue -> WORKING
            INPUT_REQUIRED.wireValue -> INPUT_REQUIRED
            COMPLETED.wireValue -> COMPLETED
            FAILED.wireValue -> FAILED
            CANCELLED.wireValue -> CANCELLED
            else -> null
        }
    }
}

/** Immutable metadata describing a server-accepted MCP task. */
data class McpTaskDescriptor(
    val taskId: String,
    val serverId: String,
    val status: McpTaskStatus,
    val statusMessage: String? = null,
    val createdAtMillis: Long,
    val lastUpdatedAtMillis: Long = createdAtMillis,
    val ttlMillis: Long? = null,
    val pollIntervalMillis: Long? = null,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** Returns the epoch millisecond expiration instant implied by [McpTaskDescriptor.ttlMillis], or null if unlimited. */
fun McpTaskDescriptor.expiresAtMillis(): Long? {
    val ttl = ttlMillis ?: return null
    if (ttl <= 0L) return createdAtMillis
    return if (createdAtMillis > Long.MAX_VALUE - ttl) Long.MAX_VALUE else createdAtMillis + ttl
}

/** Returns true when this task descriptor has a finite TTL that has elapsed by [nowEpochMillis]. */
fun McpTaskDescriptor.isExpiredAt(nowEpochMillis: Long): Boolean {
    val expiresAt = expiresAtMillis() ?: return false
    return nowEpochMillis >= expiresAt
}

/** Persisted state machine snapshot for a single MCP task. */
sealed interface McpTaskState {
    val descriptor: McpTaskDescriptor

    data class Active(
        override val descriptor: McpTaskDescriptor,
    ) : McpTaskState

    data class InputRequired(
        override val descriptor: McpTaskDescriptor,
        val prompt: McpInputRequest? = null,
    ) : McpTaskState

    data class Completed(
        override val descriptor: McpTaskDescriptor,
        val result: JsonElement,
    ) : McpTaskState

    data class Failed(
        override val descriptor: McpTaskDescriptor,
        val errorMessage: String,
        val errorCode: Int? = null,
    ) : McpTaskState

    data class Cancelled(
        override val descriptor: McpTaskDescriptor,
        val reason: String? = null,
    ) : McpTaskState
}

/** True when [McpTaskState] has reached a finalized terminal snapshot ([McpTaskState.Completed], [McpTaskState.Failed], or [McpTaskState.Cancelled]). */
val McpTaskState.isTerminal: Boolean
    get() = this is McpTaskState.Completed ||
        this is McpTaskState.Failed ||
        this is McpTaskState.Cancelled

/** Client-side correlation metadata persisted alongside an [McpTaskState] across process restarts. */
data class McpTaskMetadata(
    val toolName: String? = null,
    val threadId: String? = null,
    val callId: String? = null,
    val extra: JsonObject = JsonObject(emptyMap()),
)

/** Combined persisted task record pairing protocol [state] with client correlation [metadata]. */
data class McpTaskRecord(
    val state: McpTaskState,
    val metadata: McpTaskMetadata = McpTaskMetadata(),
)

/**
 * Extension SPI for storing and querying durable MCP task state (`io.modelcontextprotocol/tasks`).
 */
interface McpTaskStore {
    suspend fun save(state: McpTaskState)

    suspend fun get(serverId: String, taskId: String): McpTaskState?

    suspend fun list(serverId: String? = null): List<McpTaskState>

    suspend fun delete(serverId: String, taskId: String): Boolean

    suspend fun saveRecord(record: McpTaskRecord) {
        save(record.state)
    }

    suspend fun getRecord(serverId: String, taskId: String): McpTaskRecord? =
        get(serverId, taskId)?.let { McpTaskRecord(state = it) }

    suspend fun listRecords(serverId: String? = null): List<McpTaskRecord> =
        list(serverId).map { McpTaskRecord(state = it) }

    suspend fun listPending(serverId: String? = null): List<McpTaskState> =
        list(serverId).filterNot { it.isTerminal }

    suspend fun listPendingRecords(serverId: String? = null): List<McpTaskRecord> =
        listRecords(serverId).filterNot { it.state.isTerminal }

    suspend fun pruneTerminal(olderThanEpochMillis: Long): Int {
        val expired = list(serverId = null).filter { state ->
            state.isTerminal && state.descriptor.lastUpdatedAtMillis < olderThanEpochMillis
        }
        var removed = 0
        for (state in expired) {
            if (delete(state.descriptor.serverId, state.descriptor.taskId)) removed++
        }
        return removed
    }

    suspend fun pruneExpired(nowEpochMillis: Long): Int {
        val expired = list(serverId = null).filter { state ->
            state.descriptor.isExpiredAt(nowEpochMillis)
        }
        var removed = 0
        for (state in expired) {
            if (delete(state.descriptor.serverId, state.descriptor.taskId)) removed++
        }
        return removed
    }
}
