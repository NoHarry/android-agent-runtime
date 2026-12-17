package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.AuthRequiredException
import cc.noharry.agent.mcp.auth.McpAuthProvider
import cc.noharry.agent.mcp.interaction.McpInteractionHandler
import cc.noharry.agent.mcp.interaction.McpInteractionResponse
import cc.noharry.agent.mcp.interaction.McpMrtrElicitationCoordinator
import cc.noharry.agent.mcp.interaction.McpMrtrElicitationSession
import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.redirectSafeHttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Multiplatform MCP client speaking stateless MCP `2026-07-28` first-class and Legacy `2025` Stateful
 * Streamable HTTP with `AUTO` negotiation, true streaming SSE decoding, unified [McpCallOutcome] states,
 * resources and prompts APIs, and `suspend fun close()`.
 */
interface McpClient {
    val protocolMode: McpProtocolMode

    val negotiatedDialect: McpDialectKind?

    suspend fun connect(): McpConnectResult

    suspend fun connect(interactive: Boolean): McpConnectResult = connect()

    suspend fun discover(): McpCallOutcome

    suspend fun discover(interactive: Boolean): McpCallOutcome =
        call(McpMethods.SERVER_DISCOVER, JsonObject(emptyMap()), McpCallOptions(idempotent = true, interactive = interactive))

    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        options: McpCallOptions = McpCallOptions(),
    ): McpCallOutcome

    suspend fun listTools(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        call(McpMethods.TOOLS_LIST, cursorParams(cursor), McpCallOptions(idempotent = true, interactive = interactive))

    suspend fun callTool(
        name: String,
        arguments: JsonObject,
        idempotent: Boolean = false,
        options: McpCallOptions = McpCallOptions(idempotent = idempotent),
    ): McpCallOutcome = call(
        method = McpMethods.TOOLS_CALL,
        params = buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        },
        options = options.copy(idempotent = options.idempotent ?: idempotent),
    )

    suspend fun resumeInputRequired(
        method: String,
        params: JsonObject,
        requestState: JsonElement,
        inputResponses: Map<String, JsonObject>,
        options: McpCallOptions = McpCallOptions(),
    ): McpCallOutcome {
        val resubmitParams = McpMrtrElicitationCoordinator.encodeResubmitParams(params, requestState, inputResponses)
        return call(
            method = method,
            params = resubmitParams,
            options = options.copy(requestState = requestState, inputResponses = inputResponses),
        )
    }

    suspend fun resumeInputRequired(
        method: String,
        params: JsonObject,
        requestState: String,
        response: McpInteractionResponse,
        options: McpCallOptions = McpCallOptions(),
    ): McpCallOutcome = resumeInputRequired(
        method = method,
        params = params,
        requestState = JsonPrimitive(requestState),
        inputResponses = mapOf(McpMrtrElicitationSession.DEFAULT_INPUT_KEY to response.toJsonObject()),
        options = options,
    )

    suspend fun listResources(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        call(McpMethods.RESOURCES_LIST, cursorParams(cursor), McpCallOptions(idempotent = true, interactive = interactive))

    suspend fun readResource(uri: String): McpCallOutcome =
        call(McpMethods.RESOURCES_READ, buildJsonObject { put("uri", uri) }, McpCallOptions(idempotent = true))

    suspend fun listResourceTemplates(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        call(McpMethods.RESOURCES_TEMPLATES_LIST, cursorParams(cursor), McpCallOptions(idempotent = true, interactive = interactive))

    suspend fun listPrompts(cursor: String? = null, interactive: Boolean = true): McpCallOutcome =
        call(McpMethods.PROMPTS_LIST, cursorParams(cursor), McpCallOptions(idempotent = true, interactive = interactive))

    suspend fun getPrompt(name: String, arguments: Map<String, String> = emptyMap()): McpCallOutcome =
        call(
            method = McpMethods.PROMPTS_GET,
            params = buildJsonObject {
                put("name", name)
                if (arguments.isNotEmpty()) {
                    put(
                        "arguments",
                        buildJsonObject {
                            arguments.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                        },
                    )
                }
            },
            options = McpCallOptions(idempotent = true),
        )

    fun listenSubscriptions(request: McpSubscriptionRequest = McpSubscriptionRequest()): Flow<McpServerNotification>

    fun openEventStream(): Flow<McpSseEvent>

    fun addNotificationListener(listener: (McpServerNotification) -> Unit): () -> Unit

    suspend fun close()

    companion object {
        /** Creates a Streamable HTTP [McpClient] supporting `2026-07-28`, Legacy `2025`, and `AUTO` negotiation. */
        fun http(
            url: String,
            http: HttpTransport = redirectSafeHttpTransport(),
            clientName: String,
            clientVersion: String,
            headers: () -> Map<String, String> = { emptyMap() },
            query: () -> Map<String, String> = { emptyMap() },
            protocolMode: McpProtocolMode = McpProtocolMode.AUTO,
            unreachableCooldownMillis: Long = 0L,
            nowMillis: () -> Long = { KitClock.monotonicMillis() },
            retryScope: CoroutineScope? = null,
            messages: McpClientMessages = McpClientMessages.Default,
            exchangeTimeoutMillis: Long = DEFAULT_EXCHANGE_TIMEOUT_MS,
            initializeTimeoutMillis: Long = DEFAULT_INITIALIZE_TIMEOUT_MS,
            closeDeleteTimeoutMillis: Long = DEFAULT_CLOSE_DELETE_TIMEOUT_MS,
            authProvider: McpAuthProvider? = null,
            interactionHandler: McpInteractionHandler? = null,
            dialectCache: McpDialectCache = McpDialectCache(),
            dialectCacheKey: String = "$url|${protocolMode.name}",
            clientCapabilities: JsonObject = defaultClientCapabilities(interactionHandler),
            preferredLegacyProtocolVersion: String = McpProtocolVersions.LEGACY_2025_11,
            supportedProtocolVersions: List<String> = McpProtocolVersions.ALL_SUPPORTED,
            baseReconnectDelayMillis: Long = DEFAULT_RECONNECT_DELAY_MS,
            maxReconnectDelayMillis: Long = MAX_RECONNECT_DELAY_MS,
        ): McpClient = StreamableMcpClient(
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
    }
}

internal fun defaultClientCapabilities(interactionHandler: McpInteractionHandler?): JsonObject =
    if (interactionHandler == null) {
        JsonObject(emptyMap())
    } else {
        buildJsonObject {
            put(
                "elicitation",
                buildJsonObject {
                    if (interactionHandler.supportsFormElicitation) put("form", JsonObject(emptyMap()))
                    if (interactionHandler.supportsUrlElicitation) put("url", JsonObject(emptyMap()))
                },
            )
        }
    }

/**
 * Full multiplatform Streamable HTTP implementation of [McpClient] supporting `Modern2026Dialect`,
 * `Legacy2025Dialect`, and `AUTO` negotiation with per-server dialect caching.
 */
class StreamableMcpClient(
    private val url: String,
    private val headers: () -> Map<String, String>,
    private val http: HttpTransport = redirectSafeHttpTransport(),
    private val clientName: String,
    private val clientVersion: String,
    private val query: () -> Map<String, String> = { emptyMap() },
    override val protocolMode: McpProtocolMode = McpProtocolMode.AUTO,
    private val unreachableCooldownMillis: Long = 0L,
    private val nowMillis: () -> Long = { KitClock.monotonicMillis() },
    private val retryScope: CoroutineScope? = null,
    private val messages: McpClientMessages = McpClientMessages.Default,
    private val exchangeTimeoutMillis: Long = DEFAULT_EXCHANGE_TIMEOUT_MS,
    private val initializeTimeoutMillis: Long = DEFAULT_INITIALIZE_TIMEOUT_MS,
    private val closeDeleteTimeoutMillis: Long = DEFAULT_CLOSE_DELETE_TIMEOUT_MS,
    private val authProvider: McpAuthProvider? = null,
    private val interactionHandler: McpInteractionHandler? = null,
    private val dialectCache: McpDialectCache = McpDialectCache(),
    private val dialectCacheKey: String = "$url|${protocolMode.name}",
    private val clientCapabilities: JsonObject = defaultClientCapabilities(interactionHandler),
    private val preferredLegacyProtocolVersion: String = McpProtocolVersions.LEGACY_2025_11,
    private val supportedProtocolVersions: List<String> = McpProtocolVersions.ALL_SUPPORTED,
    private val baseReconnectDelayMillis: Long = DEFAULT_RECONNECT_DELAY_MS,
    private val maxReconnectDelayMillis: Long = MAX_RECONNECT_DELAY_MS,
) : McpClient {
    init {
        require(exchangeTimeoutMillis > 0L && initializeTimeoutMillis > 0L) {
            "MCP timeouts must be positive."
        }
        require(closeDeleteTimeoutMillis > 0L) { "MCP close delete timeout must be positive." }
    }

    private val stateLock = KitReentrantLock()
    private val connectMutex = Mutex()
    private val listeners = mutableListOf<(McpServerNotification) -> Unit>()
    private var unreachable: Pair<Long, McpConnectResult>? = null
    private var retrying = false
    private var connectedModern = false
    private var activeDialect: McpDialectKind? = null
    private var closeGeneration = 0L

    private val executor = McpTransportExecutor(
        url = url,
        headersProvider = headers,
        queryProvider = query,
        http = http,
        messages = messages,
        authProvider = authProvider,
        interactionHandler = interactionHandler,
        onNotification = ::dispatchNotification,
        sessionGeneration = { stateLock.withLock { closeGeneration } },
    )

    private val supportedModernVersions: Set<String> = supportedProtocolVersions
        .asSequence()
        .map(String::trim)
        .filter(McpProtocolVersions::isModern)
        .toSet()

    private val supportedLegacyVersions: Set<String> = supportedProtocolVersions
        .asSequence()
        .map(String::trim)
        .filter(McpProtocolVersions::isLegacy)
        .toSet()

    private val allowModernDialect: Boolean = supportedModernVersions.isNotEmpty()
    private val allowLegacyFallback: Boolean = supportedLegacyVersions.isNotEmpty()

    private val modernDialect = Modern2026Dialect(
        executor = executor,
        clientName = clientName,
        clientVersion = clientVersion,
        clientCapabilities = clientCapabilities,
        allowLegacyNegotiation = protocolMode == McpProtocolMode.AUTO && allowLegacyFallback,
        onNotification = ::dispatchNotification,
        initialProtocolVersion = supportedModernVersions.maxOrNull() ?: McpProtocolVersions.MODERN_2026,
        supportedProtocolVersions = supportedProtocolVersions,
        baseReconnectDelayMillis = baseReconnectDelayMillis,
        maxReconnectDelayMillis = maxReconnectDelayMillis,
    )

    private val effectivePreferredLegacyVersion: String =
        if (preferredLegacyProtocolVersion in supportedLegacyVersions || supportedLegacyVersions.isEmpty()) {
            preferredLegacyProtocolVersion
        } else {
            supportedLegacyVersions.max()
        }

    private val legacyDialect = Legacy2025Dialect(
        executor = executor,
        clientName = clientName,
        clientVersion = clientVersion,
        clientCapabilities = clientCapabilities,
        preferredVersion = effectivePreferredLegacyVersion,
        supportedLegacyVersions = supportedLegacyVersions,
        initializeTimeoutMillis = initializeTimeoutMillis,
        closeDeleteTimeoutMillis = closeDeleteTimeoutMillis,
        onNotification = ::dispatchNotification,
        baseReconnectDelayMillis = baseReconnectDelayMillis,
        maxReconnectDelayMillis = maxReconnectDelayMillis,
    )

    private val legacySseDialect = LegacySseDialect(
        executor = executor,
        clientName = clientName,
        clientVersion = clientVersion,
        clientCapabilities = clientCapabilities,
        initializeTimeoutMillis = initializeTimeoutMillis,
        onNotification = ::dispatchNotification,
    )

    override val negotiatedDialect: McpDialectKind?
        get() = stateLock.withLock { activeDialect } ?: cachedDialect()

    override suspend fun connect(): McpConnectResult = connect(interactive = true)

    override suspend fun connect(interactive: Boolean): McpConnectResult {
        checkUnreachableCooldown()?.let { return it }
        return connectMutex.withLock {
            if (isAlreadyConnected()) return@withLock OK_CONNECT_RESULT
            connectLocked(interactive)
        }
    }

    override suspend fun discover(): McpCallOutcome = discover(interactive = true)

    override suspend fun discover(interactive: Boolean): McpCallOutcome =
        call(McpMethods.SERVER_DISCOVER, JsonObject(emptyMap()), McpCallOptions(idempotent = true, interactive = interactive))

    override suspend fun call(method: String, params: JsonObject, options: McpCallOptions): McpCallOutcome =
        callDetailed(method, params, options).outcome

    internal suspend fun callDetailed(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
    ): McpDetailedCallResult {
        checkUnreachableCooldown()?.let { down ->
            return McpDetailedCallResult(
                outcome = McpCallOutcome.TransportFailure(down.errorMessage ?: "Server unreachable", retryable = true),
                rawEnvelope = down.rawMessage,
            )
        }
        val timeout = options.timeoutMillis ?: exchangeTimeoutMillis
        return when (protocolMode) {
            McpProtocolMode.LEGACY_SSE -> callLegacySse(method, params, options, timeout)
            McpProtocolMode.LEGACY_2025 -> callLegacy(method, params, options, timeout)
            McpProtocolMode.MODERN_2026 -> callModernOnly(method, params, options, timeout)
            McpProtocolMode.AUTO -> callAuto(method, params, options, timeout)
        }
    }

    override fun listenSubscriptions(request: McpSubscriptionRequest): Flow<McpServerNotification> =
        modernDialect.listenSubscriptions(request)

    override fun openEventStream(): Flow<McpSseEvent> =
        legacyDialect.openEventStream()

    override fun addNotificationListener(listener: (McpServerNotification) -> Unit): () -> Unit {
        stateLock.withLock { listeners += listener }
        return { stateLock.withLock { listeners.remove(listener) } }
    }

    override suspend fun close() {
        val detached = resetStateForClose()
        legacyDialect.sendDeleteForSession(detached)
    }

    internal fun closeNonBlocking() {
        val detached = resetStateForClose()
        if (detached?.id != null && retryScope != null) {
            retryScope.launch { legacyDialect.sendDeleteForSession(detached) }
        }
    }

    private fun resetStateForClose(): Legacy2025Dialect.Session? {
        modernDialect.markClosed()
        legacySseDialect.close()
        stateLock.withLock {
            closeGeneration++
            unreachable = null
            connectedModern = false
            activeDialect = null
        }
        return legacyDialect.detachSessionForClose()
    }

    private fun checkUnreachableCooldown(): McpConnectResult? {
        val down = stateLock.withLock {
            if (isAlreadyConnectedLocked()) null else unreachable
        } ?: return null
        val (failedAt, result) = down
        if (nowMillis() - failedAt < unreachableCooldownMillis) return result
        retryScope?.let { scope ->
            retryInBackground(scope)
            return result
        }
        return null
    }

    private fun retryInBackground(scope: CoroutineScope) {
        val retryGeneration = stateLock.withLock {
            if (retrying) null else {
                retrying = true
                closeGeneration
            }
        } ?: return
        scope.launch {
            try {
                connectMutex.withLock {
                    if (stateLock.withLock { closeGeneration != retryGeneration }) return@withLock
                    if (!isAlreadyConnected()) {
                        connectLocked(interactive = false)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AuthRequiredException) {
                // Server responded with an auth challenge in the background: it is reachable,
                // so clear unreachable cooldown without invoking interactive login.
                clearUnreachable()
            } finally {
                stateLock.withLock { retrying = false }
            }
        }
    }

    private suspend fun connectLocked(interactive: Boolean): McpConnectResult = when (protocolMode) {
        McpProtocolMode.LEGACY_SSE -> connectLegacySseLocked(interactive)
        McpProtocolMode.LEGACY_2025 -> connectLegacyLocked(interactive)
        McpProtocolMode.MODERN_2026 -> connectModernLocked(allowFallback = false, interactive = interactive)
        McpProtocolMode.AUTO -> connectAutoLocked(interactive)
    }

    private suspend fun connectLegacySseLocked(interactive: Boolean): McpConnectResult {
        val result = legacySseDialect.ensureConnected(interactive = interactive)
        if (result.ok) {
            clearUnreachable()
            val version = legacySseDialect.activeProtocolVersion ?: McpProtocolVersions.LEGACY_2024_11
            setDialect(McpDialectKind.LegacySse(version), markModernConnected = false)
        }
        return result
    }

    private suspend fun connectAutoLocked(interactive: Boolean): McpConnectResult =
        when (val cached = cachedDialect()) {
            is McpDialectKind.Modern2026 -> {
                setDialect(cached, markModernConnected = true)
                OK_CONNECT_RESULT
            }
            is McpDialectKind.Legacy2025 -> {
                legacyDialect.setPreferredVersion(compatibleLegacyVersion(cached.protocolVersion))
                connectLegacyLocked(interactive)
            }
            is McpDialectKind.LegacySse -> connectLegacySseLocked(interactive)
            null -> when {
                allowModernDialect -> connectModernLocked(allowFallback = allowLegacyFallback, interactive = interactive)
                allowLegacyFallback -> connectLegacyLocked(interactive)
                else -> McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "No supported MCP protocol versions configured.")
            }
        }

    private suspend fun connectModernLocked(allowFallback: Boolean, interactive: Boolean): McpConnectResult {
        if (!allowModernDialect) {
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "No modern MCP protocol versions configured.")
        }
        modernDialect.reset()
        return when (
            val attempt = modernDialect.call(
                method = McpMethods.SERVER_DISCOVER,
                params = JsonObject(emptyMap()),
                options = McpCallOptions(idempotent = true, interactive = interactive),
                timeoutMillis = initializeTimeoutMillis,
                allowFallbackOnNonModernError = allowFallback,
            )
        ) {
            is ModernAttemptResult.DowngradeToLegacy -> {
                if (!allowFallback) {
                    McpConnectResult(
                        McpStatus.CONNECT_ERROR,
                        errorMessage = "Server only supports legacy MCP version ${attempt.negotiatedVersion}.",
                    )
                } else {
                    legacyDialect.setPreferredVersion(compatibleLegacyVersion(attempt.negotiatedVersion))
                    connectLegacyLocked(interactive)
                }
            }
            is ModernAttemptResult.FallbackToLegacy -> {
                if (!allowFallback) {
                    McpConnectResult(
                        McpStatus.CONNECT_ERROR,
                        attempt.fallbackCause.rawBody,
                        messages.httpProblem(attempt.fallbackCause.statusCode)
                            ?: "HTTP ${attempt.fallbackCause.statusCode}",
                    )
                } else {
                    connectLegacyLocked(interactive)
                }
            }
            is ModernAttemptResult.Handled -> interpretConnectHandled(attempt)
        }
    }

    private fun interpretConnectHandled(attempt: ModernAttemptResult.Handled): McpConnectResult {
        val detail = attempt.detail
        return when (val outcome = detail.outcome) {
            is McpCallOutcome.Complete -> {
                clearUnreachable()
                setDialect(McpDialectKind.Modern2026(attempt.activeVersion), markModernConnected = true)
                OK_CONNECT_RESULT
            }
            is McpCallOutcome.RpcFailure -> {
                clearUnreachable()
                setDialect(McpDialectKind.Modern2026(attempt.activeVersion), markModernConnected = false)
                McpConnectResult(McpStatus.CONNECT_ERROR, detail.rawEnvelope, outcome.message)
            }
            is McpCallOutcome.TransportFailure -> {
                val msg = if (detail.httpStatus in 200..299 && detail.envelopeJson == null) {
                    messages.initializeRefused(detail.rawEnvelope.trim().take(RAW_HINT_CHARS))
                } else {
                    outcome.message
                }
                val failed = McpConnectResult(McpStatus.CONNECT_ERROR, detail.rawEnvelope, msg)
                recordUnreachableIfNoHttp(detail.httpStatus, failed)
                failed
            }
            else -> McpConnectResult(McpStatus.CONNECT_ERROR, detail.rawEnvelope, outcome.toString())
        }
    }

    private suspend fun connectLegacyLocked(interactive: Boolean): McpConnectResult {
        if (!allowLegacyFallback) {
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "No legacy MCP protocol versions configured.")
        }
        val attempt = legacyDialect.ensureConnectedDetailed(interactive = interactive)
        val result = attempt.result
        if (result.ok) {
            clearUnreachable()
            val version = legacyDialect.activeSession?.protocolVersion ?: effectivePreferredLegacyVersion
            setDialect(McpDialectKind.Legacy2025(version), markModernConnected = false)
        } else if (attempt.transportError) {
            recordUnreachableIfNoHttp(0, result)
        } else {
            clearUnreachable()
        }
        return result
    }

    private suspend fun callAuto(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        val cached = negotiatedDialect
        if (cached is McpDialectKind.Legacy2025) {
            if (!allowLegacyFallback) {
                return callModernOnly(method, params, options, timeoutMillis)
            }
            legacyDialect.setPreferredVersion(compatibleLegacyVersion(cached.protocolVersion))
            return callLegacy(method, params, options, timeoutMillis)
        }
        if (cached is McpDialectKind.Modern2026) {
            return callModernOnly(method, params, options, timeoutMillis)
        }
        if (method in McpMethods.SIDE_EFFECT_FREE_DISCOVERY_METHODS) {
            return probeWithSideEffectFreeMethod(method, params, options, timeoutMillis)
        }
        val connected = connect(interactive = options.interactive)
        if (!connected.ok) {
            return McpDetailedCallResult(
                outcome = McpCallOutcome.TransportFailure(connected.errorMessage ?: "MCP connect failed", retryable = true),
                rawEnvelope = connected.rawMessage,
            )
        }
        return when (negotiatedDialect) {
            is McpDialectKind.Legacy2025 -> callLegacy(method, params, options, timeoutMillis)
            else -> callModernOnly(method, params, options, timeoutMillis)
        }
    }

    private suspend fun probeWithSideEffectFreeMethod(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        if (!allowModernDialect) {
            return if (allowLegacyFallback) {
                callLegacy(method, params, options, timeoutMillis)
            } else {
                McpDetailedCallResult(McpCallOutcome.TransportFailure("No supported MCP protocol versions configured.", retryable = false))
            }
        }
        modernDialect.reset()
        return when (
            val attempt = modernDialect.call(
                method = method,
                params = params,
                options = options.copy(idempotent = true),
                timeoutMillis = timeoutMillis,
                allowFallbackOnNonModernError = allowLegacyFallback,
            )
        ) {
            is ModernAttemptResult.DowngradeToLegacy ->
                if (!allowLegacyFallback) {
                    unsupportedLegacyDetailedResult(attempt.negotiatedVersion)
                } else {
                    legacyDialect.setPreferredVersion(compatibleLegacyVersion(attempt.negotiatedVersion))
                    callLegacy(method, params, options, timeoutMillis)
                }
            is ModernAttemptResult.FallbackToLegacy ->
                if (!allowLegacyFallback) {
                    fallbackRefusedDetailedResult(attempt.fallbackCause)
                } else {
                    callLegacy(method, params, options, timeoutMillis)
                }
            is ModernAttemptResult.Handled -> recordModernHandled(attempt)
        }
    }

    private fun recordModernHandled(attempt: ModernAttemptResult.Handled): McpDetailedCallResult {
        if (attempt.detail.outcome is McpCallOutcome.Complete ||
            attempt.detail.outcome is McpCallOutcome.RpcFailure
        ) {
            clearUnreachable()
            setDialect(McpDialectKind.Modern2026(attempt.activeVersion), markModernConnected = true)
        }
        return attempt.detail
    }

    private suspend fun callModernOnly(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        if (!allowModernDialect) {
            return McpDetailedCallResult(McpCallOutcome.TransportFailure("No modern MCP protocol versions configured.", retryable = false))
        }
        modernDialect.reset()
        return when (
            val attempt = modernDialect.call(
                method = method,
                params = params,
                options = options,
                timeoutMillis = timeoutMillis,
                allowFallbackOnNonModernError = false,
            )
        ) {
            is ModernAttemptResult.Handled -> {
                if (attempt.detail.outcome is McpCallOutcome.Complete) {
                    setDialect(McpDialectKind.Modern2026(attempt.activeVersion), markModernConnected = true)
                }
                attempt.detail
            }
            is ModernAttemptResult.DowngradeToLegacy -> unsupportedLegacyDetailedResult(attempt.negotiatedVersion)
            is ModernAttemptResult.FallbackToLegacy -> fallbackRefusedDetailedResult(attempt.fallbackCause)
        }
    }

    private fun unsupportedLegacyDetailedResult(version: String): McpDetailedCallResult = McpDetailedCallResult(
        outcome = McpCallOutcome.RpcFailure(
            code = McpRpcErrorCodes.UNSUPPORTED_PROTOCOL_VERSION,
            message = "Server only supports legacy MCP version $version.",
        ),
        httpStatus = 400,
    )

    private fun fallbackRefusedDetailedResult(cause: McpHttpExchangeResult): McpDetailedCallResult = McpDetailedCallResult(
        outcome = McpCallOutcome.TransportFailure(
            message = messages.httpProblem(cause.statusCode) ?: "HTTP ${cause.statusCode}",
            statusCode = cause.statusCode,
            retryable = false,
        ),
        rawEnvelope = cause.rawBody,
        httpStatus = cause.statusCode,
    )

    private suspend fun callLegacySse(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        val result = legacySseDialect.call(method, params, options, timeoutMillis)
        legacySseDialect.activeProtocolVersion?.let { version ->
            setDialect(McpDialectKind.LegacySse(version), markModernConnected = false)
        }
        return result
    }

    private suspend fun callLegacy(
        method: String,
        params: JsonObject,
        options: McpCallOptions,
        timeoutMillis: Long,
    ): McpDetailedCallResult {
        val result = legacyDialect.call(method, params, options, timeoutMillis)
        legacyDialect.activeSession?.let { active ->
            setDialect(McpDialectKind.Legacy2025(active.protocolVersion), markModernConnected = false)
        }
        return result
    }

    private fun compatibleLegacyVersion(candidate: String): String =
        if (candidate in supportedLegacyVersions) candidate else effectivePreferredLegacyVersion

    private fun cachedDialect(): McpDialectKind? {
        if (protocolMode != McpProtocolMode.AUTO) return null
        val cached = dialectCache.get(dialectCacheKey) ?: return null
        return when (cached) {
            is McpDialectKind.Modern2026 -> if (cached.protocolVersion in supportedModernVersions) cached else null
            is McpDialectKind.Legacy2025 -> if (cached.protocolVersion in supportedLegacyVersions) cached else null
            is McpDialectKind.LegacySse -> cached
        }
    }

    private fun setDialect(kind: McpDialectKind, markModernConnected: Boolean) {
        stateLock.withLock {
            activeDialect = kind
            if (markModernConnected) connectedModern = true
        }
        if (protocolMode == McpProtocolMode.AUTO) {
            dialectCache.put(dialectCacheKey, kind)
        }
    }

    private fun recordUnreachableIfNoHttp(httpStatus: Int, failed: McpConnectResult) {
        stateLock.withLock {
            unreachable = if (httpStatus == 0) nowMillis() to failed else null
        }
    }

    private fun clearUnreachable() = stateLock.withLock {
        unreachable = null
    }

    private fun isAlreadyConnected(): Boolean = stateLock.withLock(::isAlreadyConnectedLocked)

    private fun isAlreadyConnectedLocked(): Boolean =
        connectedModern || legacyDialect.activeSession != null || legacySseDialect.isConnected()

    private fun dispatchNotification(notification: McpServerNotification) {
        val snapshot = stateLock.withLock { listeners.toList() }
        snapshot.forEach { listener -> listener(notification) }
    }
}

/** Adapts an arbitrary external [McpRpcClient] to [McpClient] so [McpToolProvider] has one unified client path. */
internal class McpRpcClientAdapter(
    private val delegate: McpRpcClient,
    private val messages: McpClientMessages = McpClientMessages.Default,
) : McpClient {
    override val protocolMode: McpProtocolMode = McpProtocolMode.LEGACY_2025
    override val negotiatedDialect: McpDialectKind? = null

    override suspend fun connect(): McpConnectResult = delegate.connect()

    override suspend fun discover(): McpCallOutcome =
        call(McpMethods.SERVER_DISCOVER, JsonObject(emptyMap()), McpCallOptions(idempotent = true))

    override suspend fun call(method: String, params: JsonObject, options: McpCallOptions): McpCallOutcome {
        val idempotent = options.idempotent ?: (method in McpMethods.DEFAULT_IDEMPOTENT_METHODS)
        val effectiveParams = applyMrtrResubmitParams(params, options)
        val response = delegate.sendRequest(method, effectiveParams)
        if (!response.ok) {
            val message = response.errorMessage ?: "MCP request failed (status=${response.statusCode})"
            return if (idempotent) {
                McpCallOutcome.TransportFailure(message = message, statusCode = null, retryable = true)
            } else {
                McpCallOutcome.UnknownOutcome(message = messages.unknownOutcome(message), causeMessage = message)
            }
        }
        val data = response.dataJson ?: return if (idempotent) {
            McpCallOutcome.TransportFailure(messages.notJsonRpc(), retryable = false)
        } else {
            McpCallOutcome.UnknownOutcome(messages.unknownOutcome(messages.notJsonRpc()))
        }
        return McpJsonRpcClassifier.classifyLegacyPayload(data, method, idempotent)
    }

    override fun listenSubscriptions(request: McpSubscriptionRequest): Flow<McpServerNotification> = emptyFlow()

    override fun openEventStream(): Flow<McpSseEvent> = emptyFlow()

    override fun addNotificationListener(listener: (McpServerNotification) -> Unit): () -> Unit = {}

    override suspend fun close() {
        delegate.close()
    }
}

private fun cursorParams(cursor: String?): JsonObject =
    if (cursor == null) JsonObject(emptyMap()) else buildJsonObject { put("cursor", cursor) }

internal const val DEFAULT_EXCHANGE_TIMEOUT_MS = 30_000L
internal const val DEFAULT_INITIALIZE_TIMEOUT_MS = 10_000L
internal const val DEFAULT_CLOSE_DELETE_TIMEOUT_MS = 2_000L
private const val DEFAULT_RECONNECT_DELAY_MS = 250L
private const val MAX_RECONNECT_DELAY_MS = 10_000L
private const val RAW_HINT_CHARS = 120
private val OK_CONNECT_RESULT = McpConnectResult(McpStatus.OK)
