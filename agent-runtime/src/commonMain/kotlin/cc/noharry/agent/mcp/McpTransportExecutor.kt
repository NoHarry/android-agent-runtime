package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.AuthRequiredException
import cc.noharry.agent.mcp.auth.McpAuthChallenge
import cc.noharry.agent.mcp.auth.McpAuthContext
import cc.noharry.agent.mcp.auth.McpAuthProvider
import cc.noharry.agent.mcp.auth.McpAuthRetryDecision
import cc.noharry.agent.mcp.interaction.McpInteractionHandler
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class McpRequestCredentials(
    val userHeaders: Map<String, String> = emptyMap(),
    val authHeader: String? = null,
    val query: Map<String, String> = emptyMap(),
)

internal data class McpHttpExchangeResult(
    val statusCode: Int,
    val headers: Map<String, List<String>> = emptyMap(),
    val bodyJson: JsonObject? = null,
    val rawBody: String = "",
    val problem: String? = null,
    val timedOut: Boolean = false,
    val transportError: Boolean = false,
    val causeMessage: String? = null,
    val invalidResponseReason: String? = null,
    val usedCredentials: McpRequestCredentials? = null,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

internal data class McpDetailedCallResult(
    val outcome: McpCallOutcome,
    val rawEnvelope: String = "",
    val envelopeJson: JsonObject? = null,
    val httpStatus: Int = 0,
)

/**
 * Shared streaming HTTP executor for both [Modern2026Dialect] and [Legacy2025Dialect].
 *
 * Uses [HttpTransport.stream] to decode `text/event-stream` responses incrementally without buffering whole
 * streams, protects [RESERVED_MCP_HEADERS], dispatches inline SSE notifications and reverse-RPC elicitation
 * requests, and handles HTTP 401/403 [McpAuthProvider] challenges.
 */
internal class McpTransportExecutor(
    val url: String,
    private val headersProvider: () -> Map<String, String>,
    private val queryProvider: () -> Map<String, String>,
    http: HttpTransport,
    val messages: McpClientMessages,
    private val authProvider: McpAuthProvider? = null,
    private val interactionHandler: McpInteractionHandler? = null,
    private val onNotification: (McpServerNotification) -> Unit = {},
    private val sessionGeneration: () -> Long = { 0L },
) {
    val http: HttpTransport = http.forStrictSingleAttempt()
    private val idLock = PlatformReentrantLock()
    private var nextRpcId = 1

    fun nextId(): Int = idLock.withLock { nextRpcId++ }

    fun buildRpcRequest(method: String, params: JsonObject, id: Int? = nextId()): JsonObject = buildJsonObject {
        put("jsonrpc", JSON_RPC_VERSION)
        id?.let { put("id", it) }
        put("method", method)
        put("params", params)
    }

    suspend fun buildRequestHeaders(
        method: String?,
        protocolHeaders: Map<String, String>,
        overrideAuthHeader: String? = null,
        interactive: Boolean = true,
    ): Map<String, String> {
        val credentials = buildRequestCredentials(method, overrideAuthHeader, interactive)
        return assembleRequestHeaders(credentials, protocolHeaders)
    }

    private suspend fun buildRequestCredentials(
        method: String?,
        overrideAuthHeader: String?,
        interactive: Boolean,
    ): McpRequestCredentials {
        val startGen = sessionGeneration()
        val sanitizedUser = sanitizeUserHeaders(headersProvider())
        val querySnapshot = LinkedHashMap(queryProvider())
        val authHeader = overrideAuthHeader ?: authProvider?.authorizationHeader(
            McpAuthContext(serverUrl = url, method = method, interactive = interactive),
        )
        if (sessionGeneration() != startGen) {
            throw CancellationException("MCP client closed while resolving credentials")
        }
        return McpRequestCredentials(sanitizedUser, authHeader, querySnapshot)
    }

    private fun assembleRequestHeaders(
        credentials: McpRequestCredentials,
        protocolHeaders: Map<String, String>,
    ): Map<String, String> = buildMap {
        putAll(credentials.userHeaders)
        if (!credentials.authHeader.isNullOrBlank()) {
            put("Authorization", sanitizeHeaderValue(credentials.authHeader))
        }
        protocolHeaders.forEach { (key, value) ->
            put(key, sanitizeHeaderValue(value))
        }
    }

    suspend fun postJsonRpc(
        method: String?,
        message: JsonObject,
        protocolHeaders: Map<String, String>,
        timeoutMillis: Long,
        idempotent: Boolean = false,
        interactive: Boolean = true,
        reverseRpcHeaders: Map<String, String> = protocolHeaders,
        onSseMeta: ((lastEventId: String?, retryMs: Long?) -> Unit)? = null,
    ): McpHttpExchangeResult {
        val startGen = sessionGeneration()
        val first = executePostOnce(
            method = method,
            message = message,
            protocolHeaders = protocolHeaders,
            timeoutMillis = timeoutMillis,
            idempotent = idempotent,
            interactive = interactive,
            overrideAuthHeader = null,
            reverseRpcHeaders = reverseRpcHeaders,
            onSseMeta = onSseMeta,
        )
        if (authProvider == null || !isAuthChallengeStatus(first.statusCode) || sessionGeneration() != startGen) return first
        val challenge = McpAuthChallenge.parse(first.statusCode, first.header("WWW-Authenticate"))
        val authCtx = McpAuthContext(
            serverUrl = url,
            method = method,
            requiredScopes = challenge.requiredScopes,
            interactive = interactive,
        )
        return when (val decision = authProvider.onAuthChallenge(authCtx, challenge)) {
            is McpAuthRetryDecision.Retry -> {
                if (sessionGeneration() != startGen) return first
                executePostOnce(
                    method = method,
                    message = message,
                    protocolHeaders = protocolHeaders,
                    timeoutMillis = timeoutMillis,
                    idempotent = idempotent,
                    interactive = interactive,
                    overrideAuthHeader = decision.authorizationHeader,
                    reverseRpcHeaders = reverseRpcHeaders,
                    onSseMeta = onSseMeta,
                )
            }
            is McpAuthRetryDecision.Fail -> first.copy(problem = decision.message)
        }
    }

    suspend fun sendDelete(
        protocolHeaders: Map<String, String>,
        timeoutMillis: Long,
        boundCredentials: McpRequestCredentials? = null,
    ) {
        val credentials = boundCredentials ?: McpRequestCredentials()
        val requestHeaders = assembleRequestHeaders(credentials, protocolHeaders)
        val request = HttpRequest(
            method = "DELETE",
            url = withQuery(url, credentials.query),
            headers = requestHeaders,
            body = null,
            retryable = false,
        )
        try {
            withTimeoutOrNull(timeoutMillis) {
                executeOrStreamSimple(request)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort session teardown; never fail close().
        }
    }

    fun openSseStream(
        httpMethod: String,
        protocolHeaders: Map<String, String>,
        body: ByteArray? = null,
        rpcMethod: String? = null,
        interactive: Boolean = true,
        onStatus: ((statusCode: Int, headers: Map<String, List<String>>) -> Unit)? = null,
        onSseMeta: ((lastEventId: String?, retryMs: Long?) -> Unit)? = null,
    ): Flow<McpSseEvent> = flow {
        val credentials = buildRequestCredentials(
            method = rpcMethod,
            overrideAuthHeader = null,
            interactive = interactive,
        )
        val requestHeaders = assembleRequestHeaders(credentials, protocolHeaders)
        val request = HttpRequest(
            method = httpMethod,
            url = withQuery(url, credentials.query),
            headers = requestHeaders,
            body = body,
            retryable = false,
        )
        val decoder = IncrementalSseDecoder(onSseMeta)
        if (!http.supportsStreaming) {
            val response = http.execute(request)
            onStatus?.invoke(response.statusCode, response.headers)
            if (response.statusCode in 200..299) {
                decoder.feedBytes(response.body).forEach { emit(it) }
                decoder.finish().forEach { emit(it) }
            }
            return@flow
        }
        var responseStatus = 0
        http.stream(request).collect { event ->
            when (event) {
                is HttpEvent.Response -> {
                    responseStatus = event.statusCode
                    onStatus?.invoke(event.statusCode, event.headers)
                }
                is HttpEvent.Data -> if (responseStatus in 200..299) {
                    decoder.feedBytes(event.bytes).forEach { emit(it) }
                }
                HttpEvent.Done -> if (responseStatus in 200..299) {
                    decoder.finish().forEach { emit(it) }
                }
            }
        }
    }

    suspend fun handleReverseRpcEnvelope(envelope: JsonObject, responseHeaders: Map<String, String>, timeoutMillis: Long) {
        val requestId = envelope["id"] ?: return
        val method = envelope.stringField("method") ?: return
        val params = (envelope["params"] as? JsonObject) ?: JsonObject(emptyMap())
        val replyPayload = buildReverseRpcReply(requestId, method, params)
        executePostOnce(
            method = null,
            message = replyPayload,
            protocolHeaders = responseHeaders,
            timeoutMillis = timeoutMillis,
            idempotent = false,
            interactive = false,
            overrideAuthHeader = null,
            reverseRpcHeaders = responseHeaders,
            onSseMeta = null,
        )
    }

    private suspend fun buildReverseRpcReply(requestId: JsonElement, method: String, params: JsonObject): JsonObject {
        val handler = interactionHandler
        if (method == McpMethods.ELICITATION_CREATE && handler != null) {
            val response = handler.handleInputRequired(parseInputRequest(params))
            return buildJsonObject {
                put("jsonrpc", JSON_RPC_VERSION)
                put("id", requestId)
                put("result", response.toJsonObject())
            }
        }
        return buildJsonObject {
            put("jsonrpc", JSON_RPC_VERSION)
            put("id", requestId)
            put(
                "error",
                buildJsonObject {
                    put("code", McpRpcErrorCodes.METHOD_NOT_FOUND)
                    put("message", "Client does not handle server request: $method")
                },
            )
        }
    }

    private suspend fun executePostOnce(
        method: String?,
        message: JsonObject,
        protocolHeaders: Map<String, String>,
        timeoutMillis: Long,
        idempotent: Boolean,
        interactive: Boolean,
        overrideAuthHeader: String?,
        reverseRpcHeaders: Map<String, String>,
        onSseMeta: ((lastEventId: String?, retryMs: Long?) -> Unit)?,
    ): McpHttpExchangeResult {
        val credentials = buildRequestCredentials(method, overrideAuthHeader, interactive)
        val requestHeaders = assembleRequestHeaders(credentials, protocolHeaders)
        val request = HttpRequest(
            method = "POST",
            url = withQuery(url, credentials.query),
            headers = requestHeaders,
            body = message.toString().encodeToByteArray(),
            retryable = idempotent,
        )
        val expectedId = message["id"]?.takeUnless { it is JsonNull }
        return try {
            withTimeoutOrNull(timeoutMillis) {
                streamOrExecuteExchange(request, expectedId, reverseRpcHeaders, timeoutMillis, onSseMeta)
            }?.copy(usedCredentials = credentials) ?: McpHttpExchangeResult(
                statusCode = 0,
                problem = messages.timedOut((timeoutMillis + 999L) / 1000L),
                timedOut = true,
                transportError = true,
                causeMessage = "Timed out after ${timeoutMillis}ms",
                usedCredentials = credentials,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: AuthRequiredException) {
            throw auth
        } catch (error: Exception) {
            val detail = error.message ?: error::class.simpleName ?: "Exception"
            McpHttpExchangeResult(
                statusCode = 0,
                problem = messages.unreachable(detail),
                transportError = true,
                causeMessage = detail,
                usedCredentials = credentials,
            )
        }
    }

    private suspend fun streamOrExecuteExchange(
        request: HttpRequest,
        expectedId: JsonElement?,
        reverseRpcHeaders: Map<String, String>,
        timeoutMillis: Long,
        onSseMeta: ((lastEventId: String?, retryMs: Long?) -> Unit)?,
    ): McpHttpExchangeResult {
        val state = ExchangeCollectorState(expectedId, onSseMeta)
        if (!http.supportsStreaming) {
            val response = http.execute(request)
            val events = flow {
                emit(HttpEvent.Response(response.statusCode, response.headers))
                if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
                emit(HttpEvent.Done)
            }
            return collectExchangeFlow(events, state, reverseRpcHeaders, timeoutMillis)
                ?: state.finalizeWithoutDone()
        }
        val streamed = collectExchangeFlow(http.stream(request), state, reverseRpcHeaders, timeoutMillis)
        if (streamed != null) return streamed
        if (state.receivedResponse) return state.finalizeWithoutDone()
        return McpHttpExchangeResult(
            statusCode = 0,
            problem = messages.unreachable("HTTP stream closed without response"),
            transportError = true,
            causeMessage = "HTTP stream closed without response",
        )
    }

    private suspend fun collectExchangeFlow(
        events: Flow<HttpEvent>,
        state: ExchangeCollectorState,
        reverseRpcHeaders: Map<String, String>,
        timeoutMillis: Long,
    ): McpHttpExchangeResult? = flow {
        events.collect { event ->
            val result = processExchangeEvent(event, state, reverseRpcHeaders, timeoutMillis)
            if (result != null) emit(result)
        }
    }.firstOrNull()

    private suspend fun processExchangeEvent(
        event: HttpEvent,
        state: ExchangeCollectorState,
        reverseRpcHeaders: Map<String, String>,
        timeoutMillis: Long,
    ): McpHttpExchangeResult? = when (event) {
        is HttpEvent.Response -> {
            state.onResponse(event.statusCode, event.headers)
            null
        }
        is HttpEvent.Data -> {
            if (state.isStreamingSse) {
                handleSseEvents(state.sseDecoder.feedBytes(event.bytes), state, reverseRpcHeaders, timeoutMillis)
            } else {
                state.appendBody(event.bytes)
                null
            }
        }
        HttpEvent.Done -> {
            if (state.isStreamingSse) {
                handleSseEvents(state.sseDecoder.finish(), state, reverseRpcHeaders, timeoutMillis)
                    ?: state.missingSseResponseResult()
            } else {
                state.finalizeBufferedBody()
            }
        }
    }

    private suspend fun handleSseEvents(
        sseEvents: List<McpSseEvent>,
        state: ExchangeCollectorState,
        reverseRpcHeaders: Map<String, String>,
        timeoutMillis: Long,
    ): McpHttpExchangeResult? {
        for (sse in sseEvents) {
            state.lastSseRaw = sse.data
            val parsed = parseJsonObjectOrNull(sse.data) ?: continue
            if (isReverseRpcRequest(parsed)) {
                handleReverseRpcEnvelope(parsed, reverseRpcHeaders, timeoutMillis)
                continue
            }
            parseServerNotification(parsed)?.let {
                onNotification(it)
                continue
            }
            if (state.expectedId != null && parsed["id"] == state.expectedId) {
                val error = validateJsonRpcResponseEnvelope(parsed, expectedId = state.expectedId)
                return if (error == null) {
                    state.buildResult(bodyJson = parsed, rawBody = sse.data)
                } else {
                    state.buildResult(bodyJson = null, rawBody = sse.data, invalidResponseReason = error.message)
                }
            }
        }
        return null
    }

    private suspend fun executeOrStreamSimple(request: HttpRequest) {
        if (http.supportsStreaming) {
            http.stream(request).collect { }
        } else {
            http.execute(request)
        }
    }

    private fun isAuthChallengeStatus(statusCode: Int): Boolean =
        statusCode == McpAuthChallenge.HTTP_UNAUTHORIZED || statusCode == McpAuthChallenge.HTTP_FORBIDDEN

    private fun isReverseRpcRequest(obj: JsonObject): Boolean =
        obj["id"] != null && obj["id"] !is JsonNull && obj.stringField("method") != null
}

private class ExchangeCollectorState(
    val expectedId: JsonElement?,
    onSseMeta: ((lastEventId: String?, retryMs: Long?) -> Unit)?,
) {
    val sseDecoder = IncrementalSseDecoder(onSseMeta)
    var receivedResponse = false
    var statusCode = 0
    var headers: Map<String, List<String>> = emptyMap()
    var isStreamingSse = false
    var lastSseRaw = ""
    private val bodyChunks = mutableListOf<ByteArray>()
    private var totalBytes = 0

    fun onResponse(status: Int, responseHeaders: Map<String, List<String>>) {
        receivedResponse = true
        statusCode = status
        headers = responseHeaders
        val contentType = responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull().orEmpty()
        isStreamingSse = status in 200..299 &&
            expectedId != null &&
            contentType.trim().lowercase().startsWith("text/event-stream")
    }

    fun appendBody(bytes: ByteArray) {
        if (bytes.isNotEmpty()) {
            bodyChunks += bytes
            totalBytes += bytes.size
        }
    }

    fun finalizeBufferedBody(): McpHttpExchangeResult {
        val raw = collectBodyString()
        if (expectedId == null && statusCode != HTTP_BAD_REQUEST) {
            return buildResult(bodyJson = null, rawBody = raw)
        }
        val parsed = parseJsonObjectOrNull(raw)
        if (parsed == null) {
            val reason = if (statusCode in 200..299 && expectedId != null) {
                "Response body is not a JSON-RPC 2.0 object."
            } else {
                null
            }
            return buildResult(bodyJson = null, rawBody = raw, invalidResponseReason = reason)
        }
        val validationError = validateJsonRpcResponseEnvelope(
            envelope = parsed,
            expectedId = expectedId,
            allowNullIdOnError = statusCode == HTTP_BAD_REQUEST,
        )
        if (validationError != null) {
            return buildResult(bodyJson = null, rawBody = raw, invalidResponseReason = validationError.message)
        }
        return buildResult(bodyJson = parsed, rawBody = raw)
    }

    fun missingSseResponseResult(): McpHttpExchangeResult = buildResult(
        bodyJson = null,
        rawBody = lastSseRaw,
        invalidResponseReason = "SSE stream ended without a valid JSON-RPC response for request id $expectedId.",
    )

    fun finalizeWithoutDone(): McpHttpExchangeResult =
        if (isStreamingSse) missingSseResponseResult() else finalizeBufferedBody()

    fun buildResult(
        bodyJson: JsonObject?,
        rawBody: String,
        invalidResponseReason: String? = null,
    ): McpHttpExchangeResult = McpHttpExchangeResult(
        statusCode = statusCode,
        headers = headers,
        bodyJson = bodyJson,
        rawBody = rawBody,
        invalidResponseReason = invalidResponseReason,
    )

    private fun collectBodyString(): String {
        if (totalBytes == 0) return ""
        if (bodyChunks.size == 1) return bodyChunks[0].decodeToString()
        val merged = ByteArray(totalBytes)
        var offset = 0
        for (chunk in bodyChunks) {
            chunk.copyInto(merged, destinationOffset = offset)
            offset += chunk.size
        }
        return merged.decodeToString()
    }
}

private const val JSON_RPC_VERSION = "2.0"
private const val HTTP_BAD_REQUEST = 400
