package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.AuthRequiredException
import cc.noharry.agent.mcp.interaction.McpMrtrElicitationCoordinator
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Thread-safe per-server cache of negotiated MCP protocol dialects ([McpDialectKind]).
 * Shared across runs/calls for the same server configuration to avoid repeated negotiation round trips.
 */
class McpDialectCache(
    private val ttlMs: Long = DEFAULT_DIALECT_CACHE_TTL_MS,
    private val nowMillis: () -> Long = { PlatformClock.monotonicMillis() },
) {
    private val lock = PlatformReentrantLock()
    private val entries = mutableMapOf<String, Entry>()

    private data class Entry(val kind: McpDialectKind, val cachedAtMillis: Long)

    fun get(serverKey: String): McpDialectKind? = lock.withLock {
        val entry = entries[serverKey] ?: return@withLock null
        if (ttlMs > 0L && nowMillis() - entry.cachedAtMillis >= ttlMs) {
            entries.remove(serverKey)
            return@withLock null
        }
        entry.kind
    }

    fun put(serverKey: String, kind: McpDialectKind) = lock.withLock {
        entries[serverKey] = Entry(kind = kind, cachedAtMillis = nowMillis())
    }

    fun invalidate(serverKey: String) {
        lock.withLock {
            entries.remove(serverKey)
        }
    }

    fun clear() = lock.withLock {
        entries.clear()
    }

    companion object {
        const val DEFAULT_DIALECT_CACHE_TTL_MS: Long = 30 * 60 * 1000L
    }
}

/** Internal result of a modern `2026-07-28` attempt, allowing `AUTO` mode to distinguish downgrade vs fallback. */
internal sealed interface ModernAttemptResult {
    data class Handled(val detail: McpDetailedCallResult, val activeVersion: String) : ModernAttemptResult

    data class DowngradeToLegacy(val negotiatedVersion: String) : ModernAttemptResult

    data class FallbackToLegacy(val fallbackCause: McpHttpExchangeResult) : ModernAttemptResult
}

/**
 * Stateless MCP `2026-07-28` dialect:
 * - No `initialize`, no `Mcp-Session-Id`
 * - Injects `_meta["io.modelcontextprotocol/protocolVersion"]`, `clientCapabilities`, and `clientInfo`
 * - Sends `MCP-Protocol-Version`, `Mcp-Method`, `Mcp-Name`, and `Mcp-Param-*` HTTP headers
 * - Handles official HTTP 400 JSON-RPC error codes `-32022` (version negotiation), `-32021` (capability),
 *   and `-32020` (header mismatch correction)
 * - Supports `server/discover` and streaming `subscriptions/listen` with `notifications/subscriptions/acknowledged`
 *   and automatic reconnect/resubscribe.
 */
internal class Modern2026Dialect(
    private val executor: McpTransportExecutor,
    private val clientName: String,
    private val clientVersion: String,
    private val clientCapabilities: JsonObject,
    private val allowLegacyNegotiation: Boolean,
    private val onNotification: (McpServerNotification) -> Unit,
    private val initialProtocolVersion: String = McpProtocolVersions.MODERN_2026,
    private val supportedProtocolVersions: List<String> = McpProtocolVersions.ALL_SUPPORTED,
    private val baseReconnectDelayMillis: Long = DEFAULT_RECONNECT_DELAY_MS,
    private val maxReconnectDelayMillis: Long = MAX_RECONNECT_DELAY_MS,
) {
    private val stateLock = PlatformReentrantLock()
    private var activeVersion: String = initialProtocolVersion
    private var closed = false

    val protocolVersion: String
        get() = stateLock.withLock { activeVersion }

    fun reset() = stateLock.withLock {
        closed = false
        activeVersion = initialProtocolVersion
    }

    fun markClosed() = stateLock.withLock {
        closed = true
    }

    suspend fun call(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
        allowFallbackOnNonModernError: Boolean,
    ): ModernAttemptResult {
        val version = protocolVersion
        val idempotent = options.idempotent ?: (method in McpMethods.DEFAULT_IDEMPOTENT_METHODS)
        val effectiveParams = applyMrtrResubmitParams(params, options)
        val headers = buildModernHeaders(version, method, effectiveParams, options.routingParams)
        val enrichedParams = enrichModernParams(effectiveParams, version, options.meta)
        val request = executor.buildRpcRequest(method, enrichedParams)
        val reply = executor.postJsonRpc(
            method = method,
            message = request,
            protocolHeaders = headers,
            timeoutMillis = timeoutMillis,
            idempotent = idempotent,
            interactive = options.interactive,
        )
        return interpretReply(
            reply = reply,
            method = method,
            params = effectiveParams,
            options = options,
            idempotent = idempotent,
            timeoutMillis = timeoutMillis,
            attemptedVersion = version,
            allowFallback = allowFallbackOnNonModernError,
            retried = false,
        )
    }

    fun listenSubscriptions(
        request: McpSubscriptionRequest,
        maxReconnectAttempts: Int = Int.MAX_VALUE,
    ): Flow<McpServerNotification> = flow {
        var lastEventId: String? = null
        var retryDelayMs = baseReconnectDelayMillis
        var attempt = 0
        while (currentCoroutineContext().isActive && !isClosed() && attempt <= maxReconnectAttempts) {
            val stopPermanently = runSubscriptionAttempt(
                request = request,
                lastEventId = lastEventId,
                interactive = attempt == 0,
                onMeta = { id, retry ->
                    if (!id.isNullOrEmpty()) lastEventId = id
                    if (retry != null && retry >= 0L) retryDelayMs = retry
                },
                onEmit = { emit(it) },
            )
            if (stopPermanently || isClosed()) break
            attempt++
            if (attempt > maxReconnectAttempts) break
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2L).coerceAtMost(maxReconnectDelayMillis)
        }
    }

    private suspend fun runSubscriptionAttempt(
        request: McpSubscriptionRequest,
        lastEventId: String?,
        interactive: Boolean,
        onMeta: (String?, Long?) -> Unit,
        onEmit: suspend (McpServerNotification) -> Unit,
    ): Boolean {
        val version = protocolVersion
        val params = buildSubscriptionParams(request, version)
        val body = executor.buildRpcRequest(McpMethods.SUBSCRIPTIONS_LISTEN, params).toString().encodeToByteArray()
        val headers = buildModernHeaders(
            version = version,
            method = McpMethods.SUBSCRIPTIONS_LISTEN,
            params = params,
            routingParams = emptyMap(),
            accept = "text/event-stream, application/json",
            lastEventId = lastEventId,
        )
        var statusCode = 0
        try {
            executor.openSseStream(
                httpMethod = "POST",
                protocolHeaders = headers,
                body = body,
                rpcMethod = McpMethods.SUBSCRIPTIONS_LISTEN,
                interactive = interactive,
                onStatus = { status, _ -> statusCode = status },
                onSseMeta = onMeta,
            ).collect { sse ->
                val obj = parseJsonObjectOrNull(sse.data) ?: return@collect
                parseServerNotification(obj)?.let { notif ->
                    onNotification(notif)
                    onEmit(notif)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: AuthRequiredException) {
            throw auth
        } catch (_: Exception) {
            return false
        }
        return statusCode in NON_RETRYABLE_SUBSCRIPTION_STATUSES
    }

    private suspend fun interpretReply(
        reply: McpHttpExchangeResult,
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        idempotent: Boolean,
        timeoutMillis: Long,
        attemptedVersion: String,
        allowFallback: Boolean,
        retried: Boolean,
    ): ModernAttemptResult {
        if (reply.transportError) {
            val outcome = mapTransportLoss(reply, idempotent, executor.messages)
            return ModernAttemptResult.Handled(McpDetailedCallResult(outcome, reply.rawBody, null, 0), attemptedVersion)
        }
        if (reply.statusCode == HTTP_BAD_REQUEST) {
            return handleHttp400(reply, method, params, options, idempotent, timeoutMillis, attemptedVersion, allowFallback, retried)
        }
        if (allowFallback && (reply.statusCode == HTTP_NOT_FOUND || reply.statusCode == HTTP_METHOD_NOT_ALLOWED)) {
            return ModernAttemptResult.FallbackToLegacy(reply)
        }
        val httpProblem = reply.problem ?: executor.messages.httpProblem(reply.statusCode)
        if (httpProblem != null) {
            val outcome = McpCallOutcome.TransportFailure(httpProblem, reply.statusCode, isRetryableHttpStatus(reply.statusCode))
            return ModernAttemptResult.Handled(McpDetailedCallResult(outcome, reply.rawBody, reply.bodyJson, reply.statusCode), attemptedVersion)
        }
        return interpretSuccessEnvelope(reply, method, idempotent, attemptedVersion, allowFallback)
    }

    private suspend fun handleHttp400(
        reply: McpHttpExchangeResult,
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        idempotent: Boolean,
        timeoutMillis: Long,
        attemptedVersion: String,
        allowFallback: Boolean,
        retried: Boolean,
    ): ModernAttemptResult {
        val errorObj = reply.bodyJson?.get("error") as? JsonObject
        val code = errorObj?.intField("code")
        val message = errorObj?.stringField("message") ?: reply.rawBody.ifBlank { "HTTP 400" }
        val data = errorObj?.get("data")?.takeUnless { it is JsonNull }
        return when (code) {
            McpRpcErrorCodes.UNSUPPORTED_PROTOCOL_VERSION -> handleVersionNegotiation(
                data = data,
                message = message,
                reply = reply,
                method = method,
                params = params,
                options = options,
                idempotent = idempotent,
                timeoutMillis = timeoutMillis,
                attemptedVersion = attemptedVersion,
                retried = retried,
            )
            McpRpcErrorCodes.CAPABILITY_UNSATISFIED -> ModernAttemptResult.Handled(
                McpDetailedCallResult(McpCallOutcome.RpcFailure(code, message, data), reply.rawBody, reply.bodyJson, HTTP_BAD_REQUEST),
                attemptedVersion,
            )
            McpRpcErrorCodes.HEADER_MISMATCH -> handleHeaderMismatch(
                data = data,
                message = message,
                reply = reply,
                method = method,
                params = params,
                options = options,
                idempotent = idempotent,
                timeoutMillis = timeoutMillis,
                attemptedVersion = attemptedVersion,
                retried = retried,
            )
            else -> if (allowFallback) {
                ModernAttemptResult.FallbackToLegacy(reply)
            } else {
                val outcome = if (code != null) {
                    McpCallOutcome.RpcFailure(code, message, data)
                } else {
                    McpCallOutcome.TransportFailure(executor.messages.httpProblem(HTTP_BAD_REQUEST) ?: "HTTP 400", HTTP_BAD_REQUEST, false)
                }
                ModernAttemptResult.Handled(McpDetailedCallResult(outcome, reply.rawBody, reply.bodyJson, HTTP_BAD_REQUEST), attemptedVersion)
            }
        }
    }

    private suspend fun handleVersionNegotiation(
        data: kotlinx.serialization.json.JsonElement?,
        message: String,
        reply: McpHttpExchangeResult,
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        idempotent: Boolean,
        timeoutMillis: Long,
        attemptedVersion: String,
        retried: Boolean,
    ): ModernAttemptResult {
        val serverVersions = extractAdvertisedVersions(data)
        val clientSupported = if (allowLegacyNegotiation) {
            supportedProtocolVersions
        } else {
            supportedProtocolVersions.filter(McpProtocolVersions::isModern)
        }
        val negotiated = McpProtocolVersions.negotiateHighest(serverVersions, clientSupported)
        if (negotiated != null && McpProtocolVersions.isLegacy(negotiated) && allowLegacyNegotiation) {
            return ModernAttemptResult.DowngradeToLegacy(negotiated)
        }
        if (negotiated != null && McpProtocolVersions.isModern(negotiated) && negotiated != attemptedVersion && !retried) {
            stateLock.withLock { activeVersion = negotiated }
            val headers = buildModernHeaders(negotiated, method, params, options.routingParams)
            val enriched = enrichModernParams(params, negotiated, options.meta)
            val retryReply = executor.postJsonRpc(
                method = method,
                message = executor.buildRpcRequest(method, enriched),
                protocolHeaders = headers,
                timeoutMillis = timeoutMillis,
                idempotent = idempotent,
                interactive = options.interactive,
            )
            return interpretReply(retryReply, method, params, options, idempotent, timeoutMillis, negotiated, false, retried = true)
        }
        val failure = McpCallOutcome.RpcFailure(McpRpcErrorCodes.UNSUPPORTED_PROTOCOL_VERSION, message, data)
        return ModernAttemptResult.Handled(McpDetailedCallResult(failure, reply.rawBody, reply.bodyJson, HTTP_BAD_REQUEST), attemptedVersion)
    }

    private suspend fun handleHeaderMismatch(
        data: kotlinx.serialization.json.JsonElement?,
        message: String,
        reply: McpHttpExchangeResult,
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        idempotent: Boolean,
        timeoutMillis: Long,
        attemptedVersion: String,
        retried: Boolean,
    ): ModernAttemptResult {
        if (retried) {
            val failure = McpCallOutcome.RpcFailure(McpRpcErrorCodes.HEADER_MISMATCH, message, data)
            return ModernAttemptResult.Handled(McpDetailedCallResult(failure, reply.rawBody, reply.bodyJson, HTTP_BAD_REQUEST), attemptedVersion)
        }
        val correctedHeaders = applyHeaderCorrections(
            baseHeaders = buildModernHeaders(attemptedVersion, method, params, options.routingParams),
            errorData = data,
        )
        val enriched = enrichModernParams(params, attemptedVersion, options.meta)
        val retryReply = executor.postJsonRpc(
            method = method,
            message = executor.buildRpcRequest(method, enriched),
            protocolHeaders = correctedHeaders,
            timeoutMillis = timeoutMillis,
            idempotent = idempotent,
            interactive = options.interactive,
        )
        return interpretReply(retryReply, method, params, options, idempotent, timeoutMillis, attemptedVersion, false, retried = true)
    }

    private fun interpretSuccessEnvelope(
        reply: McpHttpExchangeResult,
        method: String,
        idempotent: Boolean,
        attemptedVersion: String,
        allowFallback: Boolean,
    ): ModernAttemptResult {
        val body = reply.bodyJson
        if (body == null || (body["result"] == null && body["error"] == null && body["jsonrpc"] == null)) {
            val outcome = mapInvalidSuccessEnvelope(reply, idempotent, executor.messages)
            return ModernAttemptResult.Handled(McpDetailedCallResult(outcome, reply.rawBody, null, reply.statusCode), attemptedVersion)
        }
        val outcome = classifyJsonRpcEnvelope(body)
        if (allowFallback && method == McpMethods.SERVER_DISCOVER && outcome is McpCallOutcome.RpcFailure &&
            outcome.code == McpRpcErrorCodes.METHOD_NOT_FOUND
        ) {
            return ModernAttemptResult.FallbackToLegacy(reply)
        }
        return ModernAttemptResult.Handled(McpDetailedCallResult(outcome, reply.rawBody, body, reply.statusCode), attemptedVersion)
    }

    internal fun buildModernHeaders(
        version: String,
        method: String,
        params: JsonObject,
        routingParams: Map<String, String>,
        accept: String = "application/json, text/event-stream",
        lastEventId: String? = null,
    ): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Accept", accept)
        put("MCP-Protocol-Version", version)
        put("Mcp-Method", method)
        extractModernTargetName(method, params)?.let { put("Mcp-Name", it) }
        extractAutoMcpParamHeaders(params).forEach { (k, v) -> put(k, v) }
        routingParams.forEach { (key, value) ->
            val headerName = formatMcpParamHeader(key)
            val safeValue = sanitizeHeaderValue(value)
            if (headerName != null && safeValue.isNotEmpty() && safeValue.length <= MAX_HEADER_VALUE_LEN) {
                put(headerName, safeValue)
            }
        }
        lastEventId?.takeIf(String::isNotBlank)?.let { put("Last-Event-ID", sanitizeHeaderValue(it)) }
    }

    internal fun enrichModernParams(params: JsonObject, version: String, extraMeta: JsonObject?): JsonObject {
        val existingMeta = params["_meta"] as? JsonObject
        val mergedMeta = buildJsonObject {
            existingMeta?.forEach { (k, v) -> put(k, v) }
            extraMeta?.forEach { (k, v) -> put(k, v) }
            put(McpMethods.META_PROTOCOL_VERSION, version)
            put(McpMethods.META_CLIENT_CAPABILITIES, clientCapabilities)
            put(
                McpMethods.META_CLIENT_INFO,
                buildJsonObject {
                    put("name", clientName)
                    put("version", clientVersion)
                },
            )
        }
        return buildJsonObject {
            params.forEach { (k, v) -> if (k != "_meta") put(k, v) }
            put("_meta", mergedMeta)
        }
    }

    private fun buildSubscriptionParams(request: McpSubscriptionRequest, version: String): JsonObject {
        val raw = buildJsonObject {
            request.extraParams?.forEach { (k, v) -> put(k, v) }
            if (request.channels.isNotEmpty()) {
                put("channels", buildJsonArray { request.channels.forEach { add(JsonPrimitive(it)) } })
            }
            if (request.uris.isNotEmpty()) {
                put("uris", buildJsonArray { request.uris.forEach { add(JsonPrimitive(it)) } })
            }
        }
        return enrichModernParams(raw, version, extraMeta = null)
    }

    private fun isClosed(): Boolean = stateLock.withLock { closed }
}

/**
 * Stateful Legacy `2025` dialect (`2025-11-25` / `2025-06-18` / `2025-03-26`):
 * - `initialize` + `notifications/initialized` + `Mcp-Session-Id` tracking
 * - Coalesced single re-initialization on HTTP 404 expired session
 * - Streaming SSE `GET` with `Last-Event-ID` resume and reverse-RPC elicitation support
 * - Bounded `DELETE` session teardown on `suspend close()`
 */
internal class Legacy2025Dialect(
    private val executor: McpTransportExecutor,
    private val clientName: String,
    private val clientVersion: String,
    private val clientCapabilities: JsonObject,
    private val preferredVersion: String = McpProtocolVersions.LEGACY_2025_11,
    private val supportedLegacyVersions: Set<String> = McpProtocolVersions.SUPPORTED_LEGACY.toSet(),
    private val initializeTimeoutMillis: Long,
    private val closeDeleteTimeoutMillis: Long = DEFAULT_CLOSE_DELETE_TIMEOUT_MS,
    private val onNotification: (McpServerNotification) -> Unit,
    private val baseReconnectDelayMillis: Long = DEFAULT_RECONNECT_DELAY_MS,
    private val maxReconnectDelayMillis: Long = MAX_RECONNECT_DELAY_MS,
) {
    private val mutex = Mutex()
    private val stateLock = PlatformReentrantLock()
    private var session: Session? = null
    private var lastEventId: String? = null
    private var closed = false
    private var requestedVersion: String = preferredVersion

    internal data class Session(
        val id: String?,
        val protocolVersion: String,
        val teardownCredentials: McpRequestCredentials? = null,
    )

    internal data class ConnectAttempt(val result: McpConnectResult, val transportError: Boolean = false)

    val activeSession: Session?
        get() = stateLock.withLock { session }

    fun setPreferredVersion(version: String) = stateLock.withLock {
        requestedVersion = version
    }

    suspend fun ensureConnected(interactive: Boolean = true): McpConnectResult =
        ensureConnectedDetailed(interactive).result

    suspend fun ensureConnectedDetailed(interactive: Boolean = true): ConnectAttempt {
        stateLock.withLock {
            closed = false
            if (session != null) return ConnectAttempt(OK_CONNECT_RESULT)
        }
        return mutex.withLock {
            stateLock.withLock { if (session != null) return@withLock ConnectAttempt(OK_CONNECT_RESULT) }
            initializeLocked(interactive)
        }
    }

    suspend fun call(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        val connected = ensureConnected(interactive = options.interactive)
        if (!connected.ok) {
            return McpDetailedCallResult(
                outcome = McpCallOutcome.TransportFailure(connected.errorMessage ?: "MCP connect failed", retryable = true),
                rawEnvelope = connected.rawMessage,
            )
        }
        val idempotent = options.idempotent ?: (method in McpMethods.DEFAULT_IDEMPOTENT_METHODS)
        val effectiveParams = applyMrtrResubmitParams(params, options)
        val sentSession = activeSession
        var reply = sendWithSession(method, effectiveParams, sentSession, timeoutMillis, idempotent, options.interactive)
        if (reply.statusCode == HTTP_NOT_FOUND && sentSession?.id != null) {
            val reinit = reinitializeAfter404(sentSession, interactive = options.interactive)
            if (!reinit.ok) {
                return McpDetailedCallResult(
                    outcome = McpCallOutcome.TransportFailure(reinit.errorMessage ?: "MCP reconnect failed", HTTP_NOT_FOUND, retryable = true),
                    rawEnvelope = reinit.rawMessage,
                    httpStatus = HTTP_NOT_FOUND,
                )
            }
            reply = sendWithSession(method, effectiveParams, activeSession, timeoutMillis, idempotent, options.interactive)
        }
        return toDetailedResult(reply, idempotent)
    }

    fun openEventStream(maxReconnectAttempts: Int = Int.MAX_VALUE): Flow<McpSseEvent> = flow {
        var retryDelayMs = baseReconnectDelayMillis
        var attempt = 0
        while (currentCoroutineContext().isActive && !isClosed() && attempt <= maxReconnectAttempts) {
            val interactive = attempt == 0
            val currentSession = activeSession ?: run {
                val res = ensureConnected(interactive = interactive)
                if (!res.ok) return@flow
                activeSession
            }
            val resumeId = stateLock.withLock { lastEventId }
            val headers = buildGetStreamHeaders(currentSession, resumeId)
            var statusCode = 0
            try {
                executor.openSseStream(
                    httpMethod = "GET",
                    protocolHeaders = headers,
                    interactive = interactive,
                    onStatus = { status, _ -> statusCode = status },
                    onSseMeta = { id, retry ->
                        if (!id.isNullOrEmpty()) stateLock.withLock { lastEventId = id }
                        if (retry != null && retry >= 0L) retryDelayMs = retry
                    },
                ).collect { sse ->
                    handleIncomingLegacySse(sse, currentSession)
                    emit(sse)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: AuthRequiredException) {
                throw auth
            } catch (_: Exception) {
                // Reconnect with Last-Event-ID unless closed or exhausted.
            }
            if (isClosed() || statusCode in NON_RETRYABLE_LEGACY_STREAM_STATUSES) break
            attempt++
            if (attempt > maxReconnectAttempts) break
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2L).coerceAtMost(maxReconnectDelayMillis)
        }
    }

    /** Clears state immediately and returns any session that needs an HTTP `DELETE` teardown. */
    fun detachSessionForClose(): Session? = stateLock.withLock {
        closed = true
        val prev = session
        session = null
        lastEventId = null
        prev
    }

    suspend fun sendDeleteForSession(oldSession: Session?) {
        val id = oldSession?.id ?: return
        val headers = mapOf(
            "MCP-Protocol-Version" to oldSession.protocolVersion,
            "Mcp-Session-Id" to id,
        )
        executor.sendDelete(headers, closeDeleteTimeoutMillis, oldSession.teardownCredentials)
    }

    suspend fun close() {
        val prev = detachSessionForClose()
        sendDeleteForSession(prev)
    }

    private suspend fun reinitializeAfter404(expired: Session, interactive: Boolean): McpConnectResult = mutex.withLock {
        val current = stateLock.withLock { session }
        if (current !== expired && current != null) return@withLock OK_CONNECT_RESULT
        stateLock.withLock { session = null }
        initializeLocked(interactive).result
    }

    private suspend fun initializeLocked(interactive: Boolean): ConnectAttempt {
        val targetVersion = stateLock.withLock { requestedVersion }
        val params = buildJsonObject {
            put("protocolVersion", targetVersion)
            put("capabilities", clientCapabilities)
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", clientName)
                    put("version", clientVersion)
                },
            )
        }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/event-stream",
        )
        val reply = executor.postJsonRpc(
            method = McpMethods.INITIALIZE,
            message = executor.buildRpcRequest(McpMethods.INITIALIZE, params),
            protocolHeaders = headers,
            timeoutMillis = initializeTimeoutMillis,
            idempotent = true,
            interactive = interactive,
        )
        return finishInitialize(reply, interactive)
    }

    private suspend fun finishInitialize(
        reply: McpHttpExchangeResult,
        interactive: Boolean,
    ): ConnectAttempt {
        val problem = reply.problem ?: executor.messages.httpProblem(reply.statusCode)
        if (problem != null) {
            return ConnectAttempt(
                result = McpConnectResult(McpStatus.CONNECT_ERROR, reply.rawBody, problem),
                transportError = reply.transportError,
            )
        }
        val result = reply.bodyJson?.get("result") as? JsonObject
            ?: return ConnectAttempt(
                McpConnectResult(
                    McpStatus.CONNECT_ERROR,
                    reply.rawBody,
                    reply.bodyJson?.errorMessageText()
                        ?: executor.messages.initializeRefused(reply.rawBody.trim().take(RAW_HINT_CHARS)),
                ),
            )
        val rawVersion = result.stringField("protocolVersion")?.trim()?.takeIf(String::isNotEmpty)
            ?: return ConnectAttempt(
                McpConnectResult(
                    McpStatus.CONNECT_ERROR,
                    reply.rawBody,
                    "Missing legacy MCP protocolVersion in initialize response.",
                ),
            )
        val negotiatedVersion = validateLegacyProtocolVersion(rawVersion)
            ?: return ConnectAttempt(
                McpConnectResult(
                    McpStatus.CONNECT_ERROR,
                    reply.rawBody,
                    "Unsupported legacy MCP protocolVersion '$rawVersion'.",
                ),
            )
        val established = Session(
            id = reply.header("Mcp-Session-Id"),
            protocolVersion = negotiatedVersion,
            teardownCredentials = reply.usedCredentials,
        )
        val notifAttempt = sendInitializedNotification(established, interactive)
        if (notifAttempt != null) return notifAttempt
        stateLock.withLock { session = established }
        return ConnectAttempt(OK_CONNECT_RESULT)
    }

    private fun validateLegacyProtocolVersion(version: String): String? =
        version.takeIf { it in supportedLegacyVersions && McpProtocolVersions.isLegacy(it) }

    private suspend fun sendInitializedNotification(
        established: Session,
        interactive: Boolean,
    ): ConnectAttempt? {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", McpMethods.NOTIFICATIONS_INITIALIZED)
        }
        val notifReply = executor.postJsonRpc(
            method = McpMethods.NOTIFICATIONS_INITIALIZED,
            message = notif,
            protocolHeaders = buildPostHeaders(established),
            timeoutMillis = initializeTimeoutMillis,
            idempotent = false,
            interactive = interactive,
        )
        val notifProblem = notifReply.problem ?: executor.messages.httpProblem(notifReply.statusCode)
        if (!notifReply.transportError && notifProblem == null) return null
        return ConnectAttempt(
            result = McpConnectResult(
                statusCode = McpStatus.CONNECT_ERROR,
                rawMessage = notifReply.rawBody,
                errorMessage = notifProblem ?: notifReply.causeMessage ?: "notifications/initialized failed",
            ),
            transportError = notifReply.transportError,
        )
    }

    private suspend fun sendWithSession(
        method: String,
        params: JsonObject,
        currentSession: Session?,
        timeoutMillis: Long,
        idempotent: Boolean,
        interactive: Boolean,
    ): McpHttpExchangeResult {
        val headers = buildPostHeaders(currentSession)
        val message = executor.buildRpcRequest(method, params)
        return executor.postJsonRpc(
            method = method,
            message = message,
            protocolHeaders = headers,
            timeoutMillis = timeoutMillis,
            idempotent = idempotent,
            interactive = interactive,
            reverseRpcHeaders = headers,
            onSseMeta = { id, _ -> if (!id.isNullOrEmpty()) stateLock.withLock { lastEventId = id } },
        )
    }

    private suspend fun handleIncomingLegacySse(sse: McpSseEvent, currentSession: Session?) {
        val obj = parseJsonObjectOrNull(sse.data) ?: return
        if (obj["id"] != null && obj["id"] !is JsonNull && obj.stringField("method") != null) {
            executor.handleReverseRpcEnvelope(obj, buildPostHeaders(currentSession), initializeTimeoutMillis)
            return
        }
        parseServerNotification(obj)?.let(onNotification)
    }

    private fun toDetailedResult(reply: McpHttpExchangeResult, idempotent: Boolean): McpDetailedCallResult {
        if (reply.transportError) {
            return McpDetailedCallResult(mapTransportLoss(reply, idempotent, executor.messages), reply.rawBody, null, 0)
        }
        val httpProblem = reply.problem ?: executor.messages.httpProblem(reply.statusCode)
        if (httpProblem != null) {
            val outcome = McpCallOutcome.TransportFailure(httpProblem, reply.statusCode, isRetryableHttpStatus(reply.statusCode))
            return McpDetailedCallResult(outcome, reply.rawBody, reply.bodyJson, reply.statusCode)
        }
        val body = reply.bodyJson
            ?: return McpDetailedCallResult(
                mapInvalidSuccessEnvelope(reply, idempotent, executor.messages),
                reply.rawBody,
                null,
                reply.statusCode,
            )
        return McpDetailedCallResult(classifyJsonRpcEnvelope(body), reply.rawBody, body, reply.statusCode)
    }

    private fun buildPostHeaders(currentSession: Session?): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Accept", "application/json, text/event-stream")
        currentSession?.let {
            put("MCP-Protocol-Version", it.protocolVersion)
            it.id?.let { id -> put("Mcp-Session-Id", id) }
        }
    }

    private fun buildGetStreamHeaders(currentSession: Session?, resumeEventId: String?): Map<String, String> = buildMap {
        put("Accept", "text/event-stream")
        currentSession?.let {
            put("MCP-Protocol-Version", it.protocolVersion)
            it.id?.let { id -> put("Mcp-Session-Id", id) }
        }
        resumeEventId?.takeIf(String::isNotBlank)?.let { put("Last-Event-ID", it) }
    }

    private fun isClosed(): Boolean = stateLock.withLock { closed }
}

internal fun mapTransportLoss(
    reply: McpHttpExchangeResult,
    idempotent: Boolean,
    messages: McpClientMessages,
): McpCallOutcome {
    val detail = reply.problem ?: reply.causeMessage ?: "Transport failure"
    return if (idempotent) {
        McpCallOutcome.TransportFailure(message = detail, statusCode = null, retryable = true)
    } else {
        McpCallOutcome.UnknownOutcome(
            message = messages.unknownOutcome(detail),
            causeMessage = reply.causeMessage ?: detail,
        )
    }
}

internal fun mapInvalidSuccessEnvelope(
    reply: McpHttpExchangeResult,
    idempotent: Boolean,
    messages: McpClientMessages,
): McpCallOutcome {
    val reason = reply.invalidResponseReason ?: messages.notJsonRpc()
    return if (!idempotent) {
        McpCallOutcome.UnknownOutcome(
            message = messages.unknownOutcome(reason),
            causeMessage = reason,
        )
    } else {
        val detail = if (reply.invalidResponseReason != null) {
            "${messages.notJsonRpc()}: ${reply.invalidResponseReason}"
        } else {
            messages.notJsonRpc()
        }
        McpCallOutcome.TransportFailure(
            message = detail,
            statusCode = reply.statusCode,
            retryable = false,
        )
    }
}

internal fun applyMrtrResubmitParams(params: JsonObject, options: McpCallOptions): JsonObject {
    val state = options.requestState
    val responses = options.inputResponses
    return if (state != null && responses != null) {
        McpMrtrElicitationCoordinator.encodeResubmitParams(params, state, responses)
    } else {
        params
    }
}

private fun extractModernTargetName(method: String, params: JsonObject): String? {
    val raw = when (method) {
        McpMethods.TOOLS_CALL, McpMethods.PROMPTS_GET -> params.stringField("name")
        McpMethods.RESOURCES_READ -> params.stringField("uri")
        else -> null
    }
    return raw?.let(::sanitizeHeaderValue)?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_VALUE_LEN }
}

private fun extractAutoMcpParamHeaders(params: JsonObject): Map<String, String> = buildMap {
    listOf("cursor" to "Mcp-Param-Cursor", "uri" to "Mcp-Param-Uri", "taskId" to "Mcp-Param-Task-Id").forEach { (field, header) ->
        params.stringField(field)
            ?.let(::sanitizeHeaderValue)
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_VALUE_LEN }
            ?.let { put(header, it) }
    }
}

private fun extractAdvertisedVersions(data: kotlinx.serialization.json.JsonElement?): List<String> {
    val obj = data as? JsonObject ?: return emptyList()
    val list = extractStringArray(obj["supportedProtocolVersions"])
        .ifEmpty { extractStringArray(obj["supportedVersions"]) }
        .ifEmpty { extractStringArray(obj["versions"]) }
    if (list.isNotEmpty()) return list
    return listOfNotNull(obj.stringField("protocolVersion"))
}

private fun applyHeaderCorrections(
    baseHeaders: Map<String, String>,
    errorData: kotlinx.serialization.json.JsonElement?,
): Map<String, String> {
    val updated = baseHeaders.toMutableMap()
    val obj = errorData as? JsonObject ?: return updated
    val expectedMap = (obj["expectedHeaders"] as? JsonObject) ?: (obj["headers"] as? JsonObject)
    expectedMap?.forEach { (name, value) ->
        val str = (value as? JsonPrimitive)?.contentOrNull?.let(::sanitizeHeaderValue)
        if (str != null && str.isNotEmpty()) updated[name] = str
    }
    val singleHeader = obj.stringField("header")
    val singleExpected = obj.stringField("expected")
    if (!singleHeader.isNullOrBlank() && !singleExpected.isNullOrBlank()) {
        updated[singleHeader] = sanitizeHeaderValue(singleExpected)
    }
    return updated
}

private fun JsonObject.errorMessageText(): String? =
    ((this["error"] as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull

private fun isRetryableHttpStatus(statusCode: Int): Boolean =
    statusCode == 408 || statusCode == 429 || statusCode in 500..599

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private const val MAX_HEADER_VALUE_LEN = 512
private const val RAW_HINT_CHARS = 120
private const val DEFAULT_RECONNECT_DELAY_MS = 250L
private const val MAX_RECONNECT_DELAY_MS = 10_000L
private val OK_CONNECT_RESULT = McpConnectResult(McpStatus.OK)
private val NON_RETRYABLE_SUBSCRIPTION_STATUSES = setOf(400, 401, 403, 404, 405, 415)
private val NON_RETRYABLE_LEGACY_STREAM_STATUSES = setOf(401, 403, 404, 405)
