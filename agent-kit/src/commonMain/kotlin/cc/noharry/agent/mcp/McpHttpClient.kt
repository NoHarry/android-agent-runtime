package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.McpAuthProvider
import cc.noharry.agent.mcp.interaction.McpInteractionHandler
import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.redirectSafeHttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * Multiplatform MCP server client over Streamable HTTP supporting MCP `2026-07-28` (stateless) first-class,
 * Legacy `2025` (`2025-11-25` / `2025-06-18` / `2025-03-26`, stateful with `Mcp-Session-Id`), and `AUTO`
 * negotiation (default). The default transport declines redirects. Custom transports must do the same.
 *
 * Implements [McpRpcClient] for backwards compatibility with existing callers while delegating all protocol
 * work to [StreamableMcpClient] (accessible directly via [asMcpClient]).
 */
class McpHttpClient(
    url: String,
    headers: () -> Map<String, String>,
    http: HttpTransport = redirectSafeHttpTransport(),
    clientName: String,
    clientVersion: String,
    query: () -> Map<String, String> = { emptyMap() },
    unreachableCooldownMillis: Long = 0L,
    nowMillis: () -> Long = { KitClock.monotonicMillis() },
    retryScope: CoroutineScope? = null,
    messages: McpClientMessages = McpClientMessages.Default,
    exchangeTimeoutMillis: Long = DEFAULT_EXCHANGE_TIMEOUT_MS,
    initializeTimeoutMillis: Long = DEFAULT_INITIALIZE_TIMEOUT_MS,
    protocolMode: McpProtocolMode = McpProtocolMode.AUTO,
    authProvider: McpAuthProvider? = null,
    interactionHandler: McpInteractionHandler? = null,
    dialectCache: McpDialectCache = McpDialectCache(),
    dialectCacheKey: String = "$url|${protocolMode.name}",
    clientCapabilities: JsonObject = defaultClientCapabilities(interactionHandler),
    closeDeleteTimeoutMillis: Long = DEFAULT_CLOSE_DELETE_TIMEOUT_MS,
    preferredLegacyProtocolVersion: String = McpProtocolVersions.LEGACY_2025_11,
    supportedProtocolVersions: List<String> = McpProtocolVersions.ALL_SUPPORTED,
    baseReconnectDelayMillis: Long = DEFAULT_RECONNECT_DELAY_MS,
    maxReconnectDelayMillis: Long = MAX_RECONNECT_DELAY_MS,
) : McpRpcClient {
    internal val delegate: StreamableMcpClient = StreamableMcpClient(
        url = url,
        headers = headers,
        http = http,
        clientName = clientName,
        clientVersion = clientVersion,
        query = query,
        protocolMode = protocolMode,
        unreachableCooldownMillis = unreachableCooldownMillis,
        nowMillis = nowMillis,
        retryScope = retryScope,
        messages = messages,
        exchangeTimeoutMillis = exchangeTimeoutMillis,
        initializeTimeoutMillis = initializeTimeoutMillis,
        closeDeleteTimeoutMillis = closeDeleteTimeoutMillis,
        authProvider = authProvider,
        interactionHandler = interactionHandler,
        dialectCache = dialectCache,
        dialectCacheKey = dialectCacheKey,
        clientCapabilities = clientCapabilities,
        preferredLegacyProtocolVersion = preferredLegacyProtocolVersion,
        supportedProtocolVersions = supportedProtocolVersions,
        baseReconnectDelayMillis = baseReconnectDelayMillis,
        maxReconnectDelayMillis = maxReconnectDelayMillis,
    )

    val protocolMode: McpProtocolMode
        get() = delegate.protocolMode

    val negotiatedDialect: McpDialectKind?
        get() = delegate.negotiatedDialect

    /** Returns the underlying multiplatform [McpClient] with `suspend fun close()` and unified [McpCallOutcome]. */
    fun asMcpClient(): McpClient = delegate

    override suspend fun connect(): McpConnectResult = delegate.connect()

    suspend fun connect(interactive: Boolean): McpConnectResult = delegate.connect(interactive)

    override suspend fun sendRequest(method: String, params: JsonObject): McpRpcResponse {
        val detailed = delegate.callDetailed(method, params, McpCallOptions())
        val envelope = detailed.envelopeJson
        if (envelope != null && detailed.httpStatus in 200..299 && detailed.outcome is McpCallOutcome.RpcFailure) {
            return McpRpcResponse(McpStatus.OK, detailed.rawEnvelope, envelope, null)
        }
        val errorText = when (val outcome = detailed.outcome) {
            is McpCallOutcome.Complete -> return McpRpcResponse(McpStatus.OK, detailed.rawEnvelope, envelope, null)
            is McpCallOutcome.InputRequired -> return McpRpcResponse(McpStatus.OK, detailed.rawEnvelope, envelope, null)
            is McpCallOutcome.TaskAccepted -> return McpRpcResponse(McpStatus.OK, detailed.rawEnvelope, envelope, null)
            is McpCallOutcome.RpcFailure -> outcome.message
            is McpCallOutcome.TransportFailure -> outcome.message
            is McpCallOutcome.UnknownOutcome -> outcome.message
        }
        return McpRpcResponse(McpStatus.CONNECT_ERROR, detailed.rawEnvelope, envelope, errorText)
    }

    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        options: McpCallOptions = McpCallOptions(),
    ): McpCallOutcome = delegate.call(method, params, options)

    suspend fun discover(interactive: Boolean = true): McpCallOutcome = delegate.discover(interactive)

    suspend fun listResources(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        delegate.listResources(cursor, interactive)

    suspend fun readResource(uri: String): McpCallOutcome = delegate.readResource(uri)

    suspend fun listResourceTemplates(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        delegate.listResourceTemplates(cursor, interactive)

    suspend fun listPrompts(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        delegate.listPrompts(cursor, interactive)

    suspend fun getPrompt(name: String, arguments: Map<String, String> = emptyMap()): McpCallOutcome =
        delegate.getPrompt(name, arguments)

    fun listenSubscriptions(request: McpSubscriptionRequest = McpSubscriptionRequest()): Flow<McpServerNotification> =
        delegate.listenSubscriptions(request)

    fun openEventStream(): Flow<McpSseEvent> = delegate.openEventStream()

    fun addNotificationListener(listener: (McpServerNotification) -> Unit): () -> Unit =
        delegate.addNotificationListener(listener)

    /** Closes the connection and awaits bounded Legacy `DELETE` session teardown when applicable. */
    suspend fun closeSession() {
        delegate.close()
    }

    /** Forgets the session immediately (and launches bounded `DELETE` on `retryScope` when configured). */
    override fun close() {
        delegate.closeNonBlocking()
    }

    companion object {
        const val PROTOCOL_VERSION = McpProtocolVersions.MODERN_2026
        const val LEGACY_PROTOCOL_VERSION = McpProtocolVersions.LEGACY_2025_06
        private const val DEFAULT_RECONNECT_DELAY_MS = 250L
        private const val MAX_RECONNECT_DELAY_MS = 10_000L
    }
}
