package cc.noharry.agent.mcp

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-KMP Classic MCP `2024-11-05` HTTP+SSE dialect (`McpProtocolMode.LEGACY_SSE`):
 * - Opens a persistent `GET <sseUrl>` stream with `Accept: text/event-stream` and custom headers
 * - Waits for `event: endpoint` and resolves it strictly under the same origin
 * - Sends JSON-RPC requests (`initialize`, `notifications/initialized`, `tools/list`, `tools/call`)
 *   via `POST <endpoint>`, accepting either inline `200` JSON-RPC replies or `202 Accepted`
 *   with asynchronous JSON-RPC correlation by `id` over the open `GET` SSE stream.
 */
internal class LegacySseDialect(
    private val executor: McpTransportExecutor,
    private val clientName: String,
    private val clientVersion: String,
    private val clientCapabilities: JsonObject,
    private val initializeTimeoutMillis: Long,
    private val onNotification: (McpServerNotification) -> Unit,
) {
    private val connectMutex = Mutex()
    private val stateLock = KitReentrantLock()
    private var active: ActiveConnection? = null
    private var generation: Long = 0L

    internal class ActiveConnection(
        val gen: Long,
        val postUrl: String,
        val protocolVersion: String,
        val scope: CoroutineScope,
        val pending: MutableMap<String, CompletableDeferred<JsonObject>>,
    )

    val activeProtocolVersion: String?
        get() = stateLock.withLock { active?.protocolVersion }

    fun isConnected(): Boolean = stateLock.withLock { active != null }

    suspend fun ensureConnected(interactive: Boolean = true): McpConnectResult {
        if (isConnected()) return LEGACY_SSE_OK
        return connectMutex.withLock {
            if (isConnected()) return@withLock LEGACY_SSE_OK
            connectLocked(interactive)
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
                outcome = McpCallOutcome.TransportFailure(connected.errorMessage ?: "Legacy SSE connect failed", retryable = true),
                rawEnvelope = connected.rawMessage,
            )
        }
        val conn = stateLock.withLock { active }
            ?: return McpDetailedCallResult(McpCallOutcome.TransportFailure("Legacy SSE session disconnected.", retryable = true))
        val idempotent = options.idempotent ?: (method in McpMethods.DEFAULT_IDEMPOTENT_METHODS)
        val effectiveParams = applyMrtrResubmitParams(params, options)
        return sendAndClassify(conn, method, effectiveParams, timeoutMillis, idempotent, options.interactive)
    }

    fun close() {
        val prev = stateLock.withLock {
            generation++
            val old = active
            active = null
            old
        }
        if (prev != null) teardownConnection(prev, "Legacy SSE MCP client closed.")
    }

    private suspend fun connectLocked(interactive: Boolean): McpConnectResult {
        val connScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pending = LinkedHashMap<String, CompletableDeferred<JsonObject>>()
        val endpointReady = CompletableDeferred<String>()
        val gen = stateLock.withLock { ++generation }
        val streamUrlHolder = arrayOfNulls<String>(1)
        launchSseReader(connScope, gen, interactive, endpointReady, pending, streamUrlHolder)
        val postUrl = try {
            withTimeoutOrNull(initializeTimeoutMillis) { endpointReady.await() }
                ?: return failConnect(connScope, pending, "Timed out waiting for legacy SSE endpoint event.")
        } catch (cancelled: CancellationException) {
            connScope.cancel(); throw cancelled
        } catch (err: Throwable) {
            return failConnect(connScope, pending, err.message ?: "Legacy SSE handshake failed.")
        }
        streamUrlHolder[0] = postUrl
        val protoConn = ActiveConnection(gen, postUrl, McpProtocolVersions.LEGACY_2024_11, connScope, pending)
        val negotiated = sendInitialize(protoConn, interactive)
            ?: return failConnect(connScope, pending, "Legacy SSE initialize failed.")
        val notifErr = sendInitializedNotification(protoConn, interactive)
        if (notifErr != null) return failConnect(connScope, pending, notifErr)
        val finalConn = ActiveConnection(gen, postUrl, negotiated, connScope, pending)
        stateLock.withLock { active = finalConn }
        return LEGACY_SSE_OK
    }

    private fun launchSseReader(
        connScope: CoroutineScope,
        gen: Long,
        interactive: Boolean,
        endpointReady: CompletableDeferred<String>,
        pending: MutableMap<String, CompletableDeferred<JsonObject>>,
        streamUrlHolder: Array<String?>,
    ) {
        connScope.launch {
            var httpStatus = 0
            try {
                executor.openSseStream(
                    httpMethod = "GET",
                    protocolHeaders = mapOf("Accept" to "text/event-stream"),
                    interactive = interactive,
                    onStatus = { status, _ ->
                        httpStatus = status
                        if (status !in 200..299 && !endpointReady.isCompleted) {
                            val msg = executor.messages.httpProblem(status) ?: "HTTP $status"
                            endpointReady.completeExceptionally(IllegalStateException(msg))
                        }
                    },
                ).collect { sse ->
                    handleSseFrame(sse, endpointReady, pending, streamUrlHolder)
                }
                if (!endpointReady.isCompleted) {
                    val detail = if (httpStatus != 0) "HTTP $httpStatus" else "SSE stream closed before endpoint event."
                    endpointReady.completeExceptionally(IllegalStateException(detail))
                }
            } catch (cancelled: CancellationException) {
                if (!endpointReady.isCompleted) endpointReady.cancel(cancelled)
                throw cancelled
            } catch (err: Throwable) {
                if (!endpointReady.isCompleted) endpointReady.completeExceptionally(err)
            } finally {
                onStreamEnded(gen, pending)
            }
        }
    }

    private suspend fun handleSseFrame(
        sse: McpSseEvent,
        endpointReady: CompletableDeferred<String>,
        pending: MutableMap<String, CompletableDeferred<JsonObject>>,
        streamUrlHolder: Array<String?>,
    ) {
        val raw = sse.data.trim()
        if (raw.isEmpty()) return
        val isEndpointEvent = sse.event.equals("endpoint", ignoreCase = true) ||
            (!endpointReady.isCompleted && sse.event == null && !raw.startsWith("{"))
        if (isEndpointEvent) {
            runCatching { resolveLegacySseEndpoint(executor.url, raw) }
                .onSuccess { if (!endpointReady.isCompleted) endpointReady.complete(it) }
                .onFailure { if (!endpointReady.isCompleted) endpointReady.completeExceptionally(it) }
            return
        }
        val obj = parseJsonObjectOrNull(raw) ?: return
        if (obj["id"] != null && obj["id"] !is JsonNull && obj.stringField("method") != null) {
            val postUrl = streamUrlHolder[0] ?: return
            executor.handleReverseRpcEnvelope(obj, LEGACY_SSE_POST_HEADERS, initializeTimeoutMillis, targetUrlOverride = postUrl)
            return
        }
        val id = obj["id"]?.takeUnless { it is JsonNull }
        if (id != null && obj.stringField("method") == null) {
            val waiter = stateLock.withLock { pending.remove(rpcIdKey(id)) }
            waiter?.complete(obj)
            return
        }
        parseServerNotification(obj)?.let(onNotification)
    }

    private suspend fun sendInitialize(conn: ActiveConnection, interactive: Boolean): String? {
        val params = buildJsonObject {
            put("protocolVersion", McpProtocolVersions.LEGACY_2024_11)
            put("capabilities", clientCapabilities)
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", clientName)
                    put("version", clientVersion)
                },
            )
        }
        val res = sendAndClassify(conn, McpMethods.INITIALIZE, params, initializeTimeoutMillis, idempotent = true, interactive = interactive)
        val complete = res.outcome as? McpCallOutcome.Complete ?: return null
        val resultObj = complete.result as? JsonObject ?: return null
        return resultObj.stringField("protocolVersion")?.trim()?.takeIf { it.isNotEmpty() }
            ?: McpProtocolVersions.LEGACY_2024_11
    }

    private suspend fun sendInitializedNotification(conn: ActiveConnection, interactive: Boolean): String? {
        val notif = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", McpMethods.NOTIFICATIONS_INITIALIZED)
        }
        val reply = executor.postJsonRpc(
            method = McpMethods.NOTIFICATIONS_INITIALIZED,
            message = notif,
            protocolHeaders = LEGACY_SSE_POST_HEADERS,
            timeoutMillis = initializeTimeoutMillis,
            idempotent = false,
            interactive = interactive,
            targetUrlOverride = conn.postUrl,
        )
        val problem = reply.problem ?: executor.messages.httpProblem(reply.statusCode)
        return if (reply.transportError || problem != null) problem ?: reply.causeMessage ?: "notifications/initialized failed" else null
    }

    private suspend fun sendAndClassify(
        conn: ActiveConnection,
        method: String,
        params: JsonObject,
        timeoutMillis: Long,
        idempotent: Boolean,
        interactive: Boolean,
    ): McpDetailedCallResult {
        val rpcId = executor.nextId()
        val idKey = rpcId.toString()
        val waiter = CompletableDeferred<JsonObject>()
        stateLock.withLock { conn.pending[idKey] = waiter }
        val message = executor.buildRpcRequest(method, params, id = rpcId)
        val reply = try {
            executor.postJsonRpc(
                method = method,
                message = message,
                protocolHeaders = LEGACY_SSE_POST_HEADERS,
                timeoutMillis = timeoutMillis,
                idempotent = idempotent,
                interactive = interactive,
                targetUrlOverride = conn.postUrl,
            )
        } catch (t: Throwable) {
            stateLock.withLock { conn.pending.remove(idKey) }
            throw t
        }
        return finishRpcExchange(conn, idKey, waiter, reply, method, timeoutMillis, idempotent)
    }

    private suspend fun finishRpcExchange(
        conn: ActiveConnection,
        idKey: String,
        waiter: CompletableDeferred<JsonObject>,
        reply: McpHttpExchangeResult,
        method: String,
        timeoutMillis: Long,
        idempotent: Boolean,
    ): McpDetailedCallResult {
        if (reply.transportError) {
            stateLock.withLock { conn.pending.remove(idKey) }
            return McpDetailedCallResult(mapTransportLoss(reply, idempotent, executor.messages), reply.rawBody, null, 0)
        }
        val httpProblem = reply.problem ?: executor.messages.httpProblem(reply.statusCode)
        if (httpProblem != null) {
            stateLock.withLock { conn.pending.remove(idKey) }
            if (reply.statusCode == 404 || reply.statusCode == 410) invalidateIfMatching(conn.gen)
            val retryable = reply.statusCode == 408 || reply.statusCode == 429 || reply.statusCode in 500..599
            val outcome = McpCallOutcome.TransportFailure(httpProblem, reply.statusCode, retryable)
            return McpDetailedCallResult(outcome, reply.rawBody, reply.bodyJson, reply.statusCode)
        }
        val direct = reply.bodyJson
        if (direct != null) {
            stateLock.withLock { conn.pending.remove(idKey) }
            return McpDetailedCallResult(classifyMcpResponse(direct, method, idempotent), reply.rawBody, direct, reply.statusCode)
        }
        return awaitSseReply(conn, idKey, waiter, method, timeoutMillis, idempotent, reply.statusCode)
    }

    private suspend fun awaitSseReply(
        conn: ActiveConnection,
        idKey: String,
        waiter: CompletableDeferred<JsonObject>,
        method: String,
        timeoutMillis: Long,
        idempotent: Boolean,
        httpStatus: Int,
    ): McpDetailedCallResult {
        val envelope = try {
            withTimeoutOrNull(timeoutMillis) { waiter.await() }
        } catch (cancelled: CancellationException) {
            stateLock.withLock { conn.pending.remove(idKey) }
            throw cancelled
        } catch (err: Throwable) {
            stateLock.withLock { conn.pending.remove(idKey) }
            val detail = err.message ?: "Legacy SSE stream terminated before response."
            val loss = McpHttpExchangeResult(statusCode = 0, problem = detail, transportError = true, causeMessage = detail)
            return McpDetailedCallResult(mapTransportLoss(loss, idempotent, executor.messages), "", null, httpStatus)
        }
        if (envelope == null) {
            stateLock.withLock { conn.pending.remove(idKey) }
            val detail = executor.messages.timedOut((timeoutMillis + 999L) / 1000L)
            val loss = McpHttpExchangeResult(statusCode = 0, problem = detail, timedOut = true, transportError = true, causeMessage = detail)
            return McpDetailedCallResult(mapTransportLoss(loss, idempotent, executor.messages), "", null, httpStatus)
        }
        val raw = envelope.toString()
        val validation = validateJsonRpcResponseEnvelope(envelope, expectedId = JsonPrimitive(idKey.toInt()))
        if (validation != null) {
            val bad = McpHttpExchangeResult(httpStatus, rawBody = raw, invalidResponseReason = validation.message)
            return McpDetailedCallResult(mapInvalidSuccessEnvelope(bad, idempotent, executor.messages), raw, null, httpStatus)
        }
        return McpDetailedCallResult(classifyMcpResponse(envelope, method, idempotent), raw, envelope, httpStatus)
    }

    private fun failConnect(
        connScope: CoroutineScope,
        pending: MutableMap<String, CompletableDeferred<JsonObject>>,
        message: String,
    ): McpConnectResult {
        val waiters = stateLock.withLock { pending.values.toList().also { pending.clear() } }
        waiters.forEach { it.completeExceptionally(IllegalStateException(message)) }
        connScope.cancel()
        return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = message)
    }

    private fun onStreamEnded(gen: Long, pending: MutableMap<String, CompletableDeferred<JsonObject>>) {
        val waiters = stateLock.withLock {
            if (active?.gen == gen) active = null
            pending.values.toList().also { pending.clear() }
        }
        val err = IllegalStateException("Legacy SSE stream closed.")
        waiters.forEach { it.completeExceptionally(err) }
    }

    private fun invalidateIfMatching(gen: Long) {
        val old = stateLock.withLock {
            val cur = active
            if (cur?.gen == gen) { active = null; cur } else null
        }
        if (old != null) teardownConnection(old, "Legacy SSE session expired.")
    }

    private fun teardownConnection(conn: ActiveConnection, reason: String) {
        val waiters = stateLock.withLock { conn.pending.values.toList().also { conn.pending.clear() } }
        waiters.forEach { it.completeExceptionally(IllegalStateException(reason)) }
        conn.scope.cancel()
    }

    private fun rpcIdKey(id: JsonElement): String =
        (id as? JsonPrimitive)?.content ?: id.toString()

    companion object {
        private val LEGACY_SSE_OK = McpConnectResult(McpStatus.OK)
        private val LEGACY_SSE_POST_HEADERS = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/event-stream",
        )

        /** Resolves the SSE `event: endpoint` payload against [baseUrl], rejecting cross-origin redirects. */
        internal fun resolveLegacySseEndpoint(baseUrl: String, rawEndpoint: String): String {
            val cleaned = rawEndpoint.trim().substringBefore('#')
            require(cleaned.isNotEmpty()) { "Legacy SSE endpoint event was empty." }
            val (baseScheme, baseAuthority, basePath) = parseHttpOriginAndPath(baseUrl)
            if (cleaned.startsWith("http://", ignoreCase = true) || cleaned.startsWith("https://", ignoreCase = true)) {
                val (epScheme, epAuthority, _) = parseHttpOriginAndPath(cleaned)
                require(epScheme.equals(baseScheme, ignoreCase = true) && epAuthority.equals(baseAuthority, ignoreCase = true)) {
                    "Legacy SSE endpoint '$cleaned' violates same-origin policy for '$baseUrl'."
                }
                return cleaned
            }
            if (cleaned.startsWith("/")) return "$baseScheme://$baseAuthority$cleaned"
            val dir = basePath.substringBefore('?').substringBeforeLast('/', "")
            val prefix = if (dir.isEmpty()) "/" else "$dir/"
            return "$baseScheme://$baseAuthority$prefix$cleaned"
        }

        private fun parseHttpOriginAndPath(url: String): Triple<String, String, String> {
            val sep = url.indexOf("://")
            require(sep > 0) { "Invalid HTTP(S) URL: $url" }
            val scheme = url.substring(0, sep).lowercase()
            require(scheme == "http" || scheme == "https") { "Unsupported URL scheme '$scheme'." }
            val after = url.substring(sep + 3)
            val slash = after.indexOf('/')
            val query = after.indexOf('?')
            val cut = listOf(slash, query).filter { it >= 0 }.minOrNull() ?: after.length
            val authority = after.substring(0, cut)
            require(authority.isNotBlank()) { "Missing host in URL: $url" }
            val path = if (slash >= 0) after.substring(slash) else "/"
            return Triple(scheme, authority, path)
        }
    }
}
