package cc.noharry.agent.appserver.protocol.client

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondResult
import cc.noharry.agent.appserver.protocol.ClientNotifications
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsResult
import cc.noharry.agent.appserver.protocol.ConfigReloadParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerResult
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.ServerRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionDeleteParams
import cc.noharry.agent.appserver.protocol.SessionDeleteResult
import cc.noharry.agent.appserver.protocol.SessionExportMetricsParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsResult
import cc.noharry.agent.appserver.protocol.SessionForkParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSubscribeParams
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionUnsubscribeParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmCloseParams
import cc.noharry.agent.appserver.protocol.SwarmCloseResult
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.SwarmPostResult
import cc.noharry.agent.appserver.protocol.SwarmStatusParams
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnInterruptResult
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * Pure-KMP typed canonical JSON-RPC client over [MessageChannel] and [JsonRpcPeer] (`PROTOCOL_VERSION = 3`).
 *
 * Supports explicit `sessionId` mutations, independent per-client subscriptions, lossless Channel A durable
 * notifications, bounded Channel B provisional deltas, and interactive `approval/request` handling without global focus.
 */
@ExperimentalAppServerApi
class AppClient(
    channel: MessageChannel,
    scope: CoroutineScope,
    private val onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    private val onServerRequest: (suspend (JsonRpcRequest) -> JsonElement?)? = null,
    onClosed: () -> Unit = {},
    onError: (Throwable) -> Unit = {},
) {
    private val clientScope = scope
    private val startMutex = Mutex()
    private val durableSubMutex = Mutex()
    private var started = false
    private val durableSubscribers = LinkedHashSet<Channel<JsonRpcNotification>>()
    private val notificationHub = MutableSharedFlow<JsonRpcNotification>(
        replay = 0, extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val provisionalHub = MutableSharedFlow<JsonRpcNotification>(
        replay = 0, extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val peer = JsonRpcPeer(
        channel = channel, scope = scope,
        onRequest = ::handleServerRequest, onNotification = ::dispatchNotification,
        onClosed = { closeDurableSubscribers(); onClosed() }, onError = onError,
    )

    val notifications: SharedFlow<JsonRpcNotification> = notificationHub.asSharedFlow()

    /** Starts the transport loop if needed, executes `initialize`, and sends `initialized`. */
    suspend fun initialize(params: InitializeParams): InitializeResult {
        ensureStarted()
        val result = peer.request(ClientRequests.INITIALIZE, params)
        peer.notify(ClientNotifications.INITIALIZED, Empty)
        return result
    }

    /** Starts the transport loop without sending `initialize`. */
    suspend fun ensureStarted() {
        startMutex.withLock {
            if (!started) {
                started = true
                peer.start()
            }
        }
    }

    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R {
        ensureStarted()
        return peer.request(method, params)
    }

    suspend fun <P> notify(method: NotificationMethod<P>, params: P) {
        ensureStarted()
        peer.notify(method, params)
    }

    /**
     * Subscribes to typed server notifications. Channel A durable methods use an unbounded per-collector
     * channel so durable events are NEVER silently dropped under burst; Channel B provisional methods
     * (`item/delta`, `item/updated`, `item/invalidated`, `usage/updated`) use bounded drop-oldest delivery.
     */
    fun <P> notificationsOf(method: NotificationMethod<P>): Flow<P> {
        if (method.name in PROVISIONAL_METHODS) {
            return provisionalHub
                .filter { it.method == method.name }
                .mapNotNull { decodeNotification(method, it) }
        }
        return flow {
            val ch = Channel<JsonRpcNotification>(Channel.UNLIMITED)
            durableSubMutex.withLock { durableSubscribers += ch }
            try {
                for (notif in ch) {
                    if (notif.method == method.name) {
                        decodeNotification(method, notif)?.let { emit(it) }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    durableSubMutex.withLock { durableSubscribers -= ch }
                    ch.close()
                }
            }
        }
    }

    /** Opens a dedicated lossless unbounded channel receiving all Channel A durable notifications in order. */
    suspend fun openDurableChannel(): ReceiveChannel<JsonRpcNotification> {
        val ch = Channel<JsonRpcNotification>(Channel.UNLIMITED)
        durableSubMutex.withLock { durableSubscribers += ch }
        return ch
    }

    suspend fun createSession(params: SessionCreateParams = SessionCreateParams()): SessionSummaryDto =
        request(ClientRequests.SESSION_CREATE, params)

    suspend fun openSession(params: SessionOpenParams): SessionSummaryDto =
        request(ClientRequests.SESSION_OPEN, params)

    suspend fun listSessions(params: SessionListParams = SessionListParams()): SessionPageDto =
        request(ClientRequests.SESSION_LIST, params)

    suspend fun readSession(params: SessionReadParams): SessionReadResult =
        request(ClientRequests.SESSION_READ, params)

    suspend fun forkSession(params: SessionForkParams): SessionSummaryDto =
        request(ClientRequests.SESSION_FORK, params)

    suspend fun deleteSession(sessionId: String): SessionDeleteResult =
        request(ClientRequests.SESSION_DELETE, SessionDeleteParams(sessionId))

    suspend fun updateMetadata(params: SessionUpdateMetadataParams): SessionSummaryDto =
        request(ClientRequests.SESSION_UPDATE_METADATA, params)

    suspend fun subscribe(sessionId: String, afterSeq: Long? = null, focus: Boolean = false): SessionSubscribeResult =
        request(ClientRequests.SESSION_SUBSCRIBE, SessionSubscribeParams(sessionId, afterSeq, focus))

    suspend fun unsubscribe(sessionId: String) {
        request(ClientRequests.SESSION_UNSUBSCRIBE, SessionUnsubscribeParams(sessionId))
    }

    suspend fun exportMetrics(sessionId: String): SessionExportMetricsResult =
        request(ClientRequests.SESSION_EXPORT_METRICS, SessionExportMetricsParams(sessionId))

    suspend fun startTurn(params: TurnStartParams): TurnStartResult =
        request(ClientRequests.TURN_START, params)

    suspend fun steerTurn(params: TurnSteerParams): TurnSteerResult =
        request(ClientRequests.TURN_STEER, params)

    suspend fun interruptTurn(sessionId: String, reason: String? = null): TurnInterruptResult =
        request(ClientRequests.TURN_INTERRUPT, TurnInterruptParams(sessionId, reason))

    suspend fun interruptTurn(params: TurnInterruptParams): TurnInterruptResult =
        request(ClientRequests.TURN_INTERRUPT, params)

    suspend fun respondApproval(params: ApprovalRespondParams): ApprovalRespondResult =
        request(ClientRequests.APPROVAL_RESPOND, params)

    suspend fun answerQuestion(params: QuestionAnswerParams): QuestionAnswerResult =
        request(ClientRequests.QUESTION_ANSWER, params)

    suspend fun swarmStatus(sessionId: String): SwarmStatusResult =
        request(ClientRequests.SWARM_STATUS, SwarmStatusParams(sessionId))

    suspend fun swarmBoard(params: SwarmBoardParams): SwarmBoardResult =
        request(ClientRequests.SWARM_BOARD, params)

    suspend fun swarmPost(params: SwarmPostParams): SwarmPostResult =
        request(ClientRequests.SWARM_POST, params)

    suspend fun swarmClose(params: SwarmCloseParams): SwarmCloseResult =
        request(ClientRequests.SWARM_CLOSE, params)

    suspend fun getConfig(): ConfigSnapshotDto = request(ClientRequests.CONFIG_GET, Empty)

    suspend fun setConfigOption(params: ConfigSetOptionParams): ConfigSnapshotDto =
        request(ClientRequests.CONFIG_SET_OPTION, params)

    suspend fun setModel(params: ConfigSetModelParams): ConfigSnapshotDto =
        request(ClientRequests.CONFIG_SET_MODEL, params)

    suspend fun connectModel(params: ConfigConnectParams): ConfigSnapshotDto =
        request(ClientRequests.CONFIG_CONNECT, params)

    suspend fun reloadConfig(force: Boolean = false): ConfigSnapshotDto =
        request(ClientRequests.CONFIG_RELOAD, ConfigReloadParams(force))

    suspend fun fetchModels(params: ConfigFetchModelsParams = ConfigFetchModelsParams()): ConfigFetchModelsResult =
        request(ClientRequests.CONFIG_FETCH_MODELS, params)

    fun close() {
        peer.close()
        closeDurableSubscribers()
    }

    private suspend fun dispatchNotification(notif: JsonRpcNotification) {
        notificationHub.tryEmit(notif)
        if (notif.method in PROVISIONAL_METHODS) {
            provisionalHub.tryEmit(notif)
        } else {
            val subs = durableSubMutex.withLock { durableSubscribers.toList() }
            subs.forEach { it.trySend(notif) }
        }
    }

    private fun closeDurableSubscribers() {
        if (durableSubMutex.tryLock()) {
            try {
                durableSubscribers.forEach { it.close() }
                durableSubscribers.clear()
            } finally {
                durableSubMutex.unlock()
            }
        } else {
            clientScope.launch {
                durableSubMutex.withLock {
                    durableSubscribers.forEach { it.close() }
                    durableSubscribers.clear()
                }
            }
        }
    }

    private fun <P> decodeNotification(method: NotificationMethod<P>, notif: JsonRpcNotification): P? =
        runCatching { ProtocolJson.decodeFromJsonElement(method.params, notif.params ?: JsonNull) }.getOrNull()

    private suspend fun handleServerRequest(request: JsonRpcRequest): JsonElement? {
        if (request.method == ServerRequests.APPROVAL_REQUEST.name) {
            val handler = onApprovalRequest ?: throw JsonRpcException(
                JsonRpcErrorCodes.REJECTED,
                "Client does not handle interactive approval/request.",
            )
            val params = ProtocolJson.decodeFromJsonElement(
                ServerRequests.APPROVAL_REQUEST.params,
                request.params ?: JsonNull,
            )
            val reply = handler(params)
            return ProtocolJson.encodeToJsonElement(ServerRequests.APPROVAL_REQUEST.result, reply)
        }
        val custom = onServerRequest ?: throw JsonRpcException(
            JsonRpcErrorCodes.METHOD_NOT_FOUND,
            "Unhandled server request '${request.method}'.",
        )
        return custom(request)
    }

    private companion object {
        val PROVISIONAL_METHODS: Set<String> = setOf(
            ServerNotifications.ITEM_DELTA.name,
            ServerNotifications.ITEM_UPDATED.name,
            ServerNotifications.ITEM_INVALIDATED.name,
            ServerNotifications.USAGE_UPDATED.name,
        )
    }
}
