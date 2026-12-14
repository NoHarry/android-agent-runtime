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

/**
 * Extension SPI for storing and querying durable MCP task state (`io.modelcontextprotocol/tasks`).
 */
interface McpTaskStore {
    suspend fun save(state: McpTaskState)

    suspend fun get(serverId: String, taskId: String): McpTaskState?

    suspend fun list(serverId: String? = null): List<McpTaskState>

    suspend fun delete(serverId: String, taskId: String): Boolean
}
