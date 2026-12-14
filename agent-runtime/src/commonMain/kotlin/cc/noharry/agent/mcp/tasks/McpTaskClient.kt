package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.McpToolCallOutput
import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.mcp.parseInputRequest
import cc.noharry.agent.mcp.parseMcpToolCallOutput
import cc.noharry.agent.mcp.stringField
import cc.noharry.agent.platform.PlatformClock
import kotlin.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One page returned by `tasks/list`. */
data class McpTaskListPage(
    val tasks: List<McpTaskDescriptor>,
    val nextCursor: String? = null,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/**
 * Protocol client for the independent MCP Tasks extension (`io.modelcontextprotocol/tasks`):
 * `tasks/get`, `tasks/result`, `tasks/list`, `tasks/cancel`, and `notifications/tasks/status`.
 */
class McpTaskClient(
    val serverId: String,
    private val rpc: McpTaskRpcTransport,
    private val nowMillis: () -> Long = { PlatformClock.currentTimeMillis() },
) {
    constructor(
        serverId: String,
        client: McpClient,
        nowMillis: () -> Long = { PlatformClock.currentTimeMillis() },
    ) : this(
        serverId = serverId,
        rpc = McpTaskRpcTransport.fromClient(client),
        nowMillis = nowMillis,
    )

    init {
        require(serverId.isNotBlank()) { "serverId must not be blank." }
    }

    /** Queries the current descriptor of [taskId] via `tasks/get`. */
    suspend fun getTask(taskId: String): McpTaskDescriptor {
        requireTaskId(taskId)
        val params = buildJsonObject { put("taskId", taskId) }
        val response = rpc.request(McpTaskExtension.METHOD_TASKS_GET, params)
        return parseDescriptor(
            serverId = serverId,
            payload = response,
            expectedTaskId = taskId,
            method = McpTaskExtension.METHOD_TASKS_GET,
            nowMillis = nowMillis,
        )
    }

    /** Retrieves the terminal result payload of [taskId] via `tasks/result`. */
    suspend fun getTaskResult(taskId: String): JsonObject {
        requireTaskId(taskId)
        val params = buildJsonObject { put("taskId", taskId) }
        return rpc.request(McpTaskExtension.METHOD_TASKS_RESULT, params)
    }

    /** Retrieves `tasks/result` and parses it into a structured [McpToolCallOutput] via `McpOutcomeParser`. */
    suspend fun getTaskToolCallOutput(
        taskId: String,
        toolName: String = DEFAULT_TOOL_NAME,
    ): McpToolCallOutput = parseTaskToolCallOutput(
        result = getTaskResult(taskId),
        serverId = serverId,
        toolName = toolName,
    )

    /** Lists one page of server tasks via `tasks/list`. */
    suspend fun listTasks(cursor: String? = null): McpTaskListPage {
        val params = if (cursor == null) JsonObject(emptyMap()) else buildJsonObject { put("cursor", cursor) }
        val response = rpc.request(McpTaskExtension.METHOD_TASKS_LIST, params)
        val tasksEl = response["tasks"]
        val rawTasks = when (tasksEl) {
            null, JsonNull -> emptyList()
            is JsonArray -> tasksEl
            else -> throw McpTaskProtocolException(
                message = "tasks/list field 'tasks' must be a JSON array.",
                method = McpTaskExtension.METHOD_TASKS_LIST,
            )
        }
        val descriptors = rawTasks.mapIndexed { index, element ->
            val obj = element as? JsonObject ?: throw McpTaskProtocolException(
                message = "tasks/list entry at index $index must be a JSON object.",
                method = McpTaskExtension.METHOD_TASKS_LIST,
            )
            parseDescriptor(
                serverId = serverId,
                payload = obj,
                expectedTaskId = null,
                method = McpTaskExtension.METHOD_TASKS_LIST,
                nowMillis = nowMillis,
            )
        }
        val nextCursor = response.stringField("nextCursor")?.takeIf(String::isNotBlank)
        return McpTaskListPage(tasks = descriptors, nextCursor = nextCursor, raw = response)
    }

    /** Fetches all pages of `tasks/list` with cursor-cycle and [maxPages] protection. */
    suspend fun listAllTasks(maxPages: Int = DEFAULT_MAX_LIST_PAGES): List<McpTaskDescriptor> {
        require(maxPages > 0) { "maxPages must be positive." }
        val collected = mutableListOf<McpTaskDescriptor>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            if (pages >= maxPages) {
                throw McpTaskProtocolException(
                    message = "tasks/list exceeded maximum page limit of $maxPages.",
                    method = McpTaskExtension.METHOD_TASKS_LIST,
                )
            }
            val page = listTasks(cursor)
            collected += page.tasks
            pages++
            val next = page.nextCursor ?: return collected
            if (!seenCursors.add(next)) {
                throw McpTaskProtocolException(
                    message = "tasks/list returned duplicate cursor '$next'.",
                    method = McpTaskExtension.METHOD_TASKS_LIST,
                )
            }
            cursor = next
        }
    }

    /** Requests cancellation of [taskId] via `tasks/cancel`. */
    suspend fun cancelTask(taskId: String): McpTaskDescriptor {
        requireTaskId(taskId)
        val params = buildJsonObject { put("taskId", taskId) }
        val response = rpc.request(McpTaskExtension.METHOD_TASKS_CANCEL, params)
        return parseDescriptor(
            serverId = serverId,
            payload = response,
            expectedTaskId = taskId,
            method = McpTaskExtension.METHOD_TASKS_CANCEL,
            nowMillis = nowMillis,
        )
    }

    /** Parses a `notifications/tasks/status` [McpServerNotification] for this client's [serverId], or null if unrelated/invalid. */
    fun parseStatusNotification(notification: McpServerNotification): McpTaskDescriptor? =
        Companion.parseStatusNotification(serverId = serverId, notification = notification, nowMillis = nowMillis)

    companion object {
        const val DEFAULT_MAX_LIST_PAGES: Int = 50
        private const val DEFAULT_TOOL_NAME: String = "task"

        /** Parses a `notifications/tasks/status` push notification into an [McpTaskDescriptor], or null if unrelated or malformed. */
        fun parseStatusNotification(
            serverId: String,
            notification: McpServerNotification,
            nowMillis: () -> Long = { PlatformClock.currentTimeMillis() },
        ): McpTaskDescriptor? {
            val custom = notification as? McpServerNotification.Custom ?: return null
            if (custom.method != McpTaskExtension.NOTIFICATION_TASKS_STATUS) return null
            return try {
                parseDescriptor(
                    serverId = serverId,
                    payload = custom.params,
                    expectedTaskId = null,
                    method = McpTaskExtension.NOTIFICATION_TASKS_STATUS,
                    nowMillis = nowMillis,
                )
            } catch (_: McpTaskProtocolException) {
                null
            }
        }

        /** Parses a `tasks/result` [JsonObject] into a structured [McpToolCallOutput] compatible with `McpOutcomeParser`. */
        fun parseTaskToolCallOutput(
            result: JsonObject,
            serverId: String = "mcp",
            toolName: String = DEFAULT_TOOL_NAME,
        ): McpToolCallOutput = parseMcpToolCallOutput(
            result = result,
            meta = result["_meta"] as? JsonObject,
            serverId = serverId,
            toolName = toolName,
        )

        /** Strictly parses an MCP task descriptor object (`taskId`, `status`, `pollInterval`, `ttl`, `statusMessage`, `createdAt`, `lastUpdatedAt`). */
        fun parseDescriptor(
            serverId: String,
            payload: JsonObject,
            expectedTaskId: String? = null,
            method: String? = null,
            nowMillis: () -> Long = { PlatformClock.currentTimeMillis() },
        ): McpTaskDescriptor {
            val source = unwrapTaskObject(payload)
            val taskId = source.stringField("taskId")?.takeIf(String::isNotBlank)
                ?: throw McpTaskProtocolException("Task payload missing non-blank 'taskId'.", method)
            if (expectedTaskId != null && taskId != expectedTaskId) {
                throw McpTaskProtocolException(
                    message = "Expected taskId '$expectedTaskId' but received '$taskId'.",
                    method = method,
                )
            }
            val rawStatus = source.stringField("status")
            val status = McpTaskStatus.fromWireStrict(rawStatus)
                ?: throw McpTaskProtocolException("Invalid MCP task status '$rawStatus'.", method)
            val createdAt = parseTimestampField(source, "createdAt", "createdAtMillis", method) ?: nowMillis()
            val lastUpdatedAt = parseTimestampField(source, "lastUpdatedAt", "lastUpdatedAtMillis", method) ?: createdAt
            val ttl = parseNonNegativeLongField(source, listOf("ttl", "ttlMillis"), "ttl", method)
            val pollInterval = parseNonNegativeLongField(
                source,
                listOf("pollInterval", "pollIntervalMillis", "pollAfterMs"),
                "pollInterval",
                method,
            )
            return McpTaskDescriptor(
                taskId = taskId,
                serverId = serverId,
                status = status,
                statusMessage = source.stringField("statusMessage"),
                createdAtMillis = createdAt,
                lastUpdatedAtMillis = lastUpdatedAt,
                ttlMillis = ttl,
                pollIntervalMillis = pollInterval,
                raw = payload,
            )
        }
    }
}

internal fun extractTaskInputRequest(raw: JsonObject): McpInputRequest? {
    val taskObj = raw["task"] as? JsonObject
    val nested = (raw["elicitation"] as? JsonObject)
        ?: (raw["prompt"] as? JsonObject)
        ?: (raw["inputRequest"] as? JsonObject)
        ?: (taskObj?.get("elicitation") as? JsonObject)
        ?: (taskObj?.get("prompt") as? JsonObject)
        ?: (taskObj?.get("inputRequest") as? JsonObject)
    if (nested != null) {
        return parseInputRequest(nested, requestState = raw.stringField("requestState") ?: taskObj?.stringField("requestState"))
    }
    val candidate = taskObj ?: raw
    val hasStructuredPrompt = candidate["requestedSchema"] is JsonObject ||
        candidate.stringField("url") != null ||
        candidate.stringField("elicitationId") != null ||
        candidate.stringField("requestState") != null
    return if (hasStructuredPrompt) parseInputRequest(candidate) else null
}

private fun requireTaskId(taskId: String) {
    require(taskId.isNotBlank()) { "taskId must not be blank." }
}

private fun unwrapTaskObject(payload: JsonObject): JsonObject {
    val nested = payload["task"] as? JsonObject
    return if (nested != null && payload["taskId"] == null) nested else payload
}

private fun parseTimestampField(
    obj: JsonObject,
    primaryKey: String,
    fallbackKey: String,
    method: String?,
): Long? {
    val element = obj[primaryKey]?.takeUnless { it is JsonNull }
        ?: obj[fallbackKey]?.takeUnless { it is JsonNull }
        ?: return null
    val primitive = element as? JsonPrimitive
        ?: throw McpTaskProtocolException("Task field '$primaryKey' must be an ISO-8601 string or epoch millis.", method)
    if (!primitive.isString) {
        return primitive.longOrNull
            ?: throw McpTaskProtocolException("Task field '$primaryKey' must be an integer epoch millis.", method)
    }
    val text = primitive.content.trim()
    if (text.isEmpty()) {
        throw McpTaskProtocolException("Task field '$primaryKey' must not be blank.", method)
    }
    return try {
        Instant.parse(text).toEpochMilliseconds()
    } catch (error: IllegalArgumentException) {
        throw McpTaskProtocolException("Invalid ISO-8601 timestamp for '$primaryKey': '$text'.", method, error)
    }
}

private fun parseNonNegativeLongField(
    obj: JsonObject,
    keys: List<String>,
    canonicalName: String,
    method: String?,
): Long? {
    val element: JsonElement = keys.firstNotNullOfOrNull { key ->
        obj[key]?.takeUnless { it is JsonNull }
    } ?: return null
    val value = (element as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        ?: throw McpTaskProtocolException("Task field '$canonicalName' must be a non-negative integer.", method)
    if (value < 0L) {
        throw McpTaskProtocolException("Task field '$canonicalName' must be non-negative, got $value.", method)
    }
    return value
}
