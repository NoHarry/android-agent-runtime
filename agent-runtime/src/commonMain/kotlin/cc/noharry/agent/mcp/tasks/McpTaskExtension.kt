package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.IncrementalSseDecoder
import cc.noharry.agent.mcp.McpCallOptions
import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpProtocolVersions
import cc.noharry.agent.mcp.McpRpcErrorCodes
import cc.noharry.agent.mcp.McpServerDiscovery
import cc.noharry.agent.mcp.intField
import cc.noharry.agent.mcp.stringField
import cc.noharry.agent.mcp.validateJsonRpcResponseEnvelope
import cc.noharry.agent.platform.PlatformReentrantLock
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.forStrictSingleAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Constants and capability helpers for the independent MCP Tasks extension (`io.modelcontextprotocol/tasks`).
 */
object McpTaskExtension {
    const val EXTENSION_ID: String = "io.modelcontextprotocol/tasks"
    const val METHOD_TASKS_GET: String = "tasks/get"
    const val METHOD_TASKS_RESULT: String = "tasks/result"
    const val METHOD_TASKS_LIST: String = "tasks/list"
    const val METHOD_TASKS_CANCEL: String = "tasks/cancel"
    const val METHOD_TASKS_UPDATE: String = "tasks/update"
    const val NOTIFICATION_TASKS_STATUS: String = "notifications/tasks/status"
    const val META_RELATED_TASK: String = "io.modelcontextprotocol/related-task"

    /** Read-only task RPC methods safe to mark idempotent by default. */
    val READ_ONLY_METHODS: Set<String> = setOf(
        METHOD_TASKS_GET,
        METHOD_TASKS_RESULT,
        METHOD_TASKS_LIST,
    )

    /** Returns true when [discovery] advertises support for `io.modelcontextprotocol/tasks`. */
    fun supportsTasks(discovery: McpServerDiscovery): Boolean =
        supportsTasks(discovery.capabilities)

    /** Returns true when server [capabilities] advertise support for `io.modelcontextprotocol/tasks`. */
    fun supportsTasks(capabilities: JsonObject): Boolean =
        isCapabilityEnabled(findTasksCapability(capabilities))

    /** Returns true when [discovery] advertises `tasks/list` capability support. */
    fun supportsList(discovery: McpServerDiscovery): Boolean =
        supportsTaskFeature(discovery.capabilities, "list")

    /** Returns true when [discovery] advertises `tasks/cancel` capability support. */
    fun supportsCancel(discovery: McpServerDiscovery): Boolean =
        supportsTaskFeature(discovery.capabilities, "cancel")

    /** Returns true when [discovery] advertises task-augmented `tools/call` support. */
    fun supportsTaskAugmentedToolCalls(discovery: McpServerDiscovery): Boolean {
        val tasksObj = findTasksCapability(discovery.capabilities) as? JsonObject ?: return false
        val requests = tasksObj["requests"] as? JsonObject ?: return false
        val tools = requests["tools"] as? JsonObject ?: return false
        return isCapabilityEnabled(tools["call"])
    }

    /** Builds a client capabilities snippet advertising support for `io.modelcontextprotocol/tasks`. */
    fun clientCapabilities(
        list: Boolean = true,
        cancel: Boolean = true,
        toolCalls: Boolean = true,
    ): JsonObject = buildJsonObject {
        val taskCap = buildJsonObject {
            if (list) put("list", JsonObject(emptyMap()))
            if (cancel) put("cancel", JsonObject(emptyMap()))
            if (toolCalls) {
                put(
                    "requests",
                    buildJsonObject {
                        put("tools", buildJsonObject { put("call", JsonObject(emptyMap())) })
                    },
                )
            }
        }
        put("tasks", taskCap)
        put("extensions", buildJsonObject { put(EXTENSION_ID, taskCap) })
    }

    private fun supportsTaskFeature(capabilities: JsonObject, feature: String): Boolean {
        val tasksObj = findTasksCapability(capabilities) as? JsonObject ?: return false
        return isCapabilityEnabled(tasksObj[feature])
    }

    private fun findTasksCapability(capabilities: JsonObject): JsonElement? {
        val extensions = capabilities["extensions"] as? JsonObject
        extensions?.get(EXTENSION_ID)?.let { return it }
        capabilities[EXTENSION_ID]?.let { return it }
        capabilities["tasks"]?.let { return it }
        val experimental = capabilities["experimental"] as? JsonObject
        experimental?.get(EXTENSION_ID)?.let { return it }
        return experimental?.get("tasks")
    }

    private fun isCapabilityEnabled(element: JsonElement?): Boolean = when (element) {
        null, JsonNull -> false
        is JsonPrimitive -> element.booleanOrNull == true
        is JsonObject -> {
            val enabled = (element["enabled"] as? JsonPrimitive)?.booleanOrNull
            enabled != false
        }
        else -> false
    }
}

/** Base exception for `io.modelcontextprotocol/tasks` client, transport, and protocol failures. */
open class McpTaskException(
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Server returned a JSON-RPC `error` response for a task RPC method. */
class McpTaskRpcException(
    val code: Int,
    override val message: String,
    val data: JsonElement? = null,
    val method: String? = null,
) : McpTaskException(message) {
    /** True when the error code indicates a transient server/internal error safe to retry without finalizing the task. */
    val isTransientServerError: Boolean
        get() = !hasStructuredNonRetryableFlag() && (
            code == CODE_INTERNAL_ERROR ||
                (code in SERVER_ERROR_CODE_RANGE && code !in NON_TRANSIENT_SERVER_CODES && !hasStructuredTaskNotFoundData())
            )

    /** True when the error code, structured error data, or explicit message indicates an unknown or server-expired task. */
    val isTaskNotFound: Boolean
        get() {
            if (isTransientServerError) return false
            if (code in EXPLICIT_TASK_NOT_FOUND_CODES || hasStructuredTaskNotFoundData()) return true
            val normalized = message.lowercase()
            if (code == CODE_INVALID_PARAMS) {
                return INVALID_PARAMS_TASK_NOT_FOUND_HINTS.any { normalized.contains(it) }
            }
            return EXPLICIT_TASK_NOT_FOUND_PHRASES.any { normalized.contains(it) }
        }

    /** True when the error message explicitly indicates the task was cancelled and is not a transient server error. */
    val isTaskCancelled: Boolean
        get() = !isTransientServerError &&
            message.lowercase().let { it.contains("cancelled") || it.contains("canceled") }

    internal fun isTransientTaskResultError(): Boolean =
        isTransientServerError || hasStructuredRetryableFlag()

    private fun hasStructuredNonRetryableFlag(): Boolean {
        val obj = data as? JsonObject ?: return false
        return obj.booleanField("retryable") == false || obj.booleanField("transient") == false
    }

    private fun hasStructuredTaskNotFoundData(): Boolean {
        val obj = data as? JsonObject ?: return false
        if (obj.booleanField("taskNotFound") == true || obj.booleanField("taskExpired") == true) {
            return true
        }
        return STRUCTURED_ERROR_KEYS.any { key ->
            val value = obj.stringField(key)?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')
            value != null && value in TASK_NOT_FOUND_DATA_VALUES
        }
    }

    private fun hasStructuredRetryableFlag(): Boolean {
        val obj = data as? JsonObject ?: return false
        return obj.booleanField("retryable") == true || obj.booleanField("transient") == true
    }

    companion object {
        const val CODE_INVALID_PARAMS: Int = -32602
        const val CODE_INTERNAL_ERROR: Int = -32603
        const val CODE_TASK_NOT_FOUND: Int = -32002
        private const val CODE_REQUEST_TIMEOUT: Int = -32001
        private val SERVER_ERROR_CODE_RANGE = -32099..-32000
        private val EXPLICIT_TASK_NOT_FOUND_CODES = setOf(CODE_TASK_NOT_FOUND, -32004, -32040)
        private val NON_TRANSIENT_SERVER_CODES = EXPLICIT_TASK_NOT_FOUND_CODES + setOf(
            McpRpcErrorCodes.HEADER_MISMATCH,
            McpRpcErrorCodes.CAPABILITY_UNSATISFIED,
            McpRpcErrorCodes.UNSUPPORTED_PROTOCOL_VERSION,
            McpRpcErrorCodes.URL_ELICITATION_REQUIRED,
        )
        private val INVALID_PARAMS_TASK_NOT_FOUND_HINTS = listOf(
            "task",
            "not found",
            "unknown",
            "expired",
            "no such",
        )
        private val EXPLICIT_TASK_NOT_FOUND_PHRASES = listOf(
            "task not found",
            "unknown task",
            "task expired",
            "task has expired",
            "no such task",
            "task does not exist",
        )
        private val STRUCTURED_ERROR_KEYS = listOf("code", "error", "errorCode", "reason", "type", "kind")
        private val TASK_NOT_FOUND_DATA_VALUES = setOf(
            "task_not_found",
            "tasknotfound",
            "task_expired",
            "taskexpired",
            "unknown_task",
            "unknowntask",
            "no_such_task",
            "nosuchtask",
        )
    }
}

private fun JsonObject.booleanField(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

/** HTTP or transport error while executing a task RPC request. */
class McpTaskTransportException(
    override val message: String,
    val statusCode: Int? = null,
    val retryable: Boolean = true,
    val method: String? = null,
    cause: Throwable? = null,
) : McpTaskException(message, cause) {
    /** True when the HTTP status indicates the task resource no longer exists (404/410). */
    val isHttpGoneOrNotFound: Boolean
        get() = statusCode == HTTP_NOT_FOUND || statusCode == HTTP_GONE

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_GONE = 410
    }
}

/** Server returned a malformed or contract-violating task payload. */
class McpTaskProtocolException(
    override val message: String,
    val method: String? = null,
    cause: Throwable? = null,
) : McpTaskException(message, cause)

/**
 * Lightweight RPC adapter decoupling `io.modelcontextprotocol/tasks` from any specific [McpClient] implementation.
 */
fun interface McpTaskRpcTransport {
    suspend fun request(method: String, params: JsonObject): JsonObject

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS: Long = 30_000L

        /** Adapts any [McpClient] into an [McpTaskRpcTransport]. */
        fun fromClient(
            client: McpClient,
            optionsProvider: (method: String, params: JsonObject) -> McpCallOptions = ::defaultTaskCallOptions,
        ): McpTaskRpcTransport = McpTaskRpcTransport { method, params ->
            val outcome = client.call(method, params, optionsProvider(method, params))
            unwrapClientOutcome(method, outcome)
        }

        /** Adapts a raw [HttpTransport] endpoint into a standalone JSON-RPC [McpTaskRpcTransport]. */
        fun fromHttp(
            url: String,
            http: HttpTransport,
            headers: () -> Map<String, String> = { emptyMap() },
            protocolVersion: String = McpProtocolVersions.MODERN_2026,
            timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        ): McpTaskRpcTransport = HttpMcpTaskRpcTransport(
            url = url,
            http = http,
            headersProvider = headers,
            protocolVersion = protocolVersion,
            timeoutMillis = timeoutMillis,
        )
    }
}

private fun defaultTaskCallOptions(method: String, params: JsonObject): McpCallOptions {
    val taskId = params.stringField("taskId")
    val routing = if (taskId != null) mapOf("taskId" to taskId) else emptyMap()
    return McpCallOptions(
        idempotent = method in McpTaskExtension.READ_ONLY_METHODS,
        routingParams = routing,
    )
}

private fun unwrapClientOutcome(method: String, outcome: McpCallOutcome): JsonObject = when (outcome) {
    is McpCallOutcome.Complete -> {
        val obj = outcome.result as? JsonObject
            ?: throw McpTaskProtocolException("Task RPC $method returned non-object result.", method)
        mergeMetaIfAbsent(obj, outcome.meta)
    }
    is McpCallOutcome.TaskAccepted -> outcome.raw
    is McpCallOutcome.InputRequired -> outcome.raw
    is McpCallOutcome.RpcFailure -> throw McpTaskRpcException(
        code = outcome.code,
        message = outcome.message,
        data = outcome.data,
        method = method,
    )
    is McpCallOutcome.TransportFailure -> throw McpTaskTransportException(
        message = outcome.message,
        statusCode = outcome.statusCode,
        retryable = outcome.retryable,
        method = method,
    )
    is McpCallOutcome.UnknownOutcome -> throw McpTaskTransportException(
        message = outcome.message,
        statusCode = null,
        retryable = false,
        method = method,
    )
}

private fun mergeMetaIfAbsent(obj: JsonObject, meta: JsonObject?): JsonObject {
    if (meta == null || obj["_meta"] != null) return obj
    return buildJsonObject {
        obj.forEach { (key, value) -> put(key, value) }
        put("_meta", meta)
    }
}

private class HttpMcpTaskRpcTransport(
    private val url: String,
    http: HttpTransport,
    private val headersProvider: () -> Map<String, String>,
    private val protocolVersion: String,
    private val timeoutMillis: Long,
) : McpTaskRpcTransport {
    private val http: HttpTransport = http.forStrictSingleAttempt()
    init {
        require(url.isNotBlank()) { "url must not be blank." }
        require(timeoutMillis > 0L) { "timeoutMillis must be positive." }
    }

    private val idLock = PlatformReentrantLock()
    private var nextId = 1L

    override suspend fun request(method: String, params: JsonObject): JsonObject {
        val id = idLock.withLock { nextId++ }
        val payload = buildJsonObject {
            put("jsonrpc", JSON_RPC_VERSION)
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val idempotent = method in McpTaskExtension.READ_ONLY_METHODS
        val httpRequest = HttpRequest(
            method = "POST",
            url = url,
            headers = buildHeaders(method),
            body = payload.toString().encodeToByteArray(),
            retryable = idempotent,
        )
        val envelope = executeExchange(method, id, httpRequest)
        return decodeRpcEnvelope(method, envelope)
    }

    private fun buildHeaders(method: String): Map<String, String> = buildMap {
        putAll(headersProvider())
        put("Content-Type", "application/json")
        put("Accept", "application/json, text/event-stream")
        put("MCP-Protocol-Version", protocolVersion)
        put("Mcp-Method", method)
    }

    private suspend fun executeExchange(
        method: String,
        expectedId: Long,
        request: HttpRequest,
    ): JsonObject {
        val idempotent = method in McpTaskExtension.READ_ONLY_METHODS
        val response = try {
            withTimeoutOrNull(timeoutMillis) { collectResponse(request, expectedId) }
                ?: throw McpTaskTransportException(
                    message = "Task RPC $method timed out after ${timeoutMillis}ms.",
                    retryable = idempotent,
                    method = method,
                )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (taskError: McpTaskException) {
            throw taskError
        } catch (error: Exception) {
            throw McpTaskTransportException(
                message = error.message ?: error::class.simpleName ?: "Task transport failure",
                retryable = idempotent,
                method = method,
                cause = error,
            )
        }
        return validateHttpResponse(method, response)
    }

    private suspend fun collectResponse(request: HttpRequest, expectedId: Long): RawHttpExchange {
        val collector = TaskHttpCollector(expectedId)
        if (!http.supportsStreaming) {
            val response = http.execute(request)
            val events = flow {
                emit(HttpEvent.Response(response.statusCode, response.headers))
                if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
                emit(HttpEvent.Done)
            }
            return collectFromFlow(events, collector) ?: collector.finish()
        }
        val matched = collectFromFlow(http.stream(request), collector)
        if (matched != null) return matched
        if (collector.sawResponse) return collector.finish()
        throw McpTaskTransportException(
            message = "HTTP stream closed without response.",
            retryable = request.retryable,
        )
    }

    private suspend fun collectFromFlow(
        events: Flow<HttpEvent>,
        collector: TaskHttpCollector,
    ): RawHttpExchange? = flow {
        events.collect { event ->
            collector.onEvent(event)?.let { emit(it) }
        }
    }.firstOrNull()

    private fun validateHttpResponse(method: String, exchange: RawHttpExchange): JsonObject {
        val envelope = exchange.envelope
        if (exchange.statusCode in 200..299) {
            return envelope ?: throw McpTaskProtocolException(
                message = "Task RPC $method returned non-JSON body.",
                method = method,
            )
        }
        if (envelope?.get("error") is JsonObject) {
            return envelope
        }
        val retryable = (exchange.statusCode == 429 || exchange.statusCode >= 500) &&
            method in McpTaskExtension.READ_ONLY_METHODS
        throw McpTaskTransportException(
            message = "Task RPC $method failed with HTTP ${exchange.statusCode}.",
            statusCode = exchange.statusCode,
            retryable = retryable,
            method = method,
        )
    }

    private fun decodeRpcEnvelope(method: String, envelope: JsonObject): JsonObject {
        val error = envelope["error"] as? JsonObject
        if (error != null) {
            throw McpTaskRpcException(
                code = error.intField("code") ?: -1,
                message = error.stringField("message") ?: error.toString(),
                data = error["data"]?.takeUnless { it is JsonNull },
                method = method,
            )
        }
        val result = envelope["result"] as? JsonObject
            ?: throw McpTaskProtocolException("Task RPC $method response missing object result.", method)
        return mergeMetaIfAbsent(result, envelope["_meta"] as? JsonObject)
    }
}

private data class RawHttpExchange(
    val statusCode: Int,
    val envelope: JsonObject?,
)

private class TaskHttpCollector(
    private val expectedId: Long,
) {
    var sawResponse: Boolean = false
    private var statusCode: Int = 0
    private var isSse: Boolean = false
    private val sseDecoder = IncrementalSseDecoder()
    private val chunks = mutableListOf<ByteArray>()
    private var totalBytes = 0

    fun onEvent(event: HttpEvent): RawHttpExchange? = when (event) {
        is HttpEvent.Response -> onResponseEvent(event)
        is HttpEvent.Data -> onDataEvent(event)
        HttpEvent.Done -> finish()
    }

    fun finish(): RawHttpExchange = if (isSse) {
        matchSseEnvelope(expectedId, statusCode, sseDecoder.finish()) ?: RawHttpExchange(statusCode, null)
    } else {
        val parsed = parseJsonObjectSafely(mergeByteChunks(chunks, totalBytes))
        val valid = parsed?.takeIf {
            validateJsonRpcResponseEnvelope(
                envelope = it,
                expectedId = JsonPrimitive(expectedId),
                allowNullIdOnError = statusCode !in 200..299,
            ) == null
        }
        RawHttpExchange(statusCode, valid)
    }

    private fun onResponseEvent(event: HttpEvent.Response): RawHttpExchange? {
        sawResponse = true
        statusCode = event.statusCode
        val contentType = event.headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull().orEmpty()
        isSse = statusCode in 200..299 && contentType.trim().lowercase().startsWith("text/event-stream")
        return null
    }

    private fun onDataEvent(event: HttpEvent.Data): RawHttpExchange? {
        if (isSse) return matchSseEnvelope(expectedId, statusCode, sseDecoder.feedBytes(event.bytes))
        if (event.bytes.isNotEmpty()) {
            chunks += event.bytes
            totalBytes += event.bytes.size
        }
        return null
    }
}

private fun matchSseEnvelope(
    expectedId: Long,
    statusCode: Int,
    events: List<cc.noharry.agent.mcp.McpSseEvent>,
): RawHttpExchange? {
    val expected = JsonPrimitive(expectedId)
    for (event in events) {
        val obj = parseJsonObjectSafely(event.data) ?: continue
        if (validateJsonRpcResponseEnvelope(obj, expectedId = expected) == null) {
            return RawHttpExchange(statusCode, obj)
        }
    }
    return null
}

private fun mergeByteChunks(chunks: List<ByteArray>, totalBytes: Int): String {
    if (totalBytes == 0) return ""
    if (chunks.size == 1) return chunks[0].decodeToString()
    val merged = ByteArray(totalBytes)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(merged, destinationOffset = offset)
        offset += chunk.size
    }
    return merged.decodeToString()
}

private fun parseJsonObjectSafely(raw: String): JsonObject? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    return try {
        Json.parseToJsonElement(trimmed) as? JsonObject
    } catch (_: Exception) {
        null
    }
}

private const val JSON_RPC_VERSION = "2.0"
