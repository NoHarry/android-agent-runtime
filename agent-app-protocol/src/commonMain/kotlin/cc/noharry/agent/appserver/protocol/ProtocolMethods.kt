package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.KSerializer

/** Who sends a method, and whether it is answered. */
enum class MethodKind {
    CLIENT_REQUEST,
    CLIENT_NOTIFICATION,
    SERVER_REQUEST,
    SERVER_NOTIFICATION,
}

/** One method as the schema lists it: its name, who sends it, and how its params and its result (requests) look. */
class ProtocolMethod(val name: String, val kind: MethodKind, val params: KSerializer<*>, val result: KSerializer<*>? = null)

/** Client-to-server canonical JSON-RPC requests (`PROTOCOL_VERSION = 3`). Every session/turn method carries explicit `sessionId`. */
@ExperimentalAppServerApi
object ClientRequests {
    val INITIALIZE = RequestMethod("initialize", InitializeParams.serializer(), InitializeResult.serializer())

    val SESSION_CREATE = RequestMethod("session/create", SessionCreateParams.serializer(), SessionSummaryDto.serializer())
    val SESSION_OPEN = RequestMethod("session/open", SessionOpenParams.serializer(), SessionSummaryDto.serializer())
    val SESSION_LIST = RequestMethod("session/list", SessionListParams.serializer(), SessionPageDto.serializer())
    val SESSION_READ = RequestMethod("session/read", SessionReadParams.serializer(), SessionReadResult.serializer())
    val SESSION_FORK = RequestMethod("session/fork", SessionForkParams.serializer(), SessionSummaryDto.serializer())
    val SESSION_DELETE = RequestMethod("session/delete", SessionDeleteParams.serializer(), SessionDeleteResult.serializer())
    val SESSION_UPDATE_METADATA = RequestMethod("session/updateMetadata", SessionUpdateMetadataParams.serializer(), SessionSummaryDto.serializer())
    val SESSION_SUBSCRIBE = RequestMethod("session/subscribe", SessionSubscribeParams.serializer(), SessionSubscribeResult.serializer())
    val SESSION_UNSUBSCRIBE = RequestMethod("session/unsubscribe", SessionUnsubscribeParams.serializer(), Empty.serializer())
    val SESSION_EXPORT_METRICS = RequestMethod("session/exportMetrics", SessionExportMetricsParams.serializer(), SessionExportMetricsResult.serializer())

    val TURN_START = RequestMethod("turn/start", TurnStartParams.serializer(), TurnStartResult.serializer())
    val TURN_STEER = RequestMethod("turn/steer", TurnSteerParams.serializer(), TurnSteerResult.serializer())
    val TURN_INTERRUPT = RequestMethod("turn/interrupt", TurnInterruptParams.serializer(), TurnInterruptResult.serializer())

    val APPROVAL_RESPOND = RequestMethod("approval/respond", ApprovalRespondParams.serializer(), ApprovalRespondResult.serializer())
    val QUESTION_ANSWER = RequestMethod("question/answer", QuestionAnswerParams.serializer(), QuestionAnswerResult.serializer())

    val SWARM_STATUS = RequestMethod("swarm/status", SwarmStatusParams.serializer(), SwarmStatusResult.serializer())
    val SWARM_BOARD = RequestMethod("swarm/board", SwarmBoardParams.serializer(), SwarmBoardResult.serializer())
    val SWARM_POST = RequestMethod("swarm/post", SwarmPostParams.serializer(), SwarmPostResult.serializer())
    val SWARM_CLOSE = RequestMethod("swarm/close", SwarmCloseParams.serializer(), SwarmCloseResult.serializer())

    val CONFIG_GET = RequestMethod("config/get", Empty.serializer(), ConfigSnapshotDto.serializer())
    val CONFIG_SET_OPTION = RequestMethod("config/setOption", ConfigSetOptionParams.serializer(), ConfigSnapshotDto.serializer())
    val CONFIG_SET_MODEL = RequestMethod("config/setModel", ConfigSetModelParams.serializer(), ConfigSnapshotDto.serializer())
    val CONFIG_CONNECT = RequestMethod("config/connect", ConfigConnectParams.serializer(), ConfigSnapshotDto.serializer())
    val CONFIG_RELOAD = RequestMethod("config/reload", ConfigReloadParams.serializer(), ConfigSnapshotDto.serializer())
    val CONFIG_FETCH_MODELS = RequestMethod("config/fetchModels", ConfigFetchModelsParams.serializer(), ConfigFetchModelsResult.serializer())

    val all: List<RequestMethod<*, *>> = listOf(
        INITIALIZE,
        SESSION_CREATE, SESSION_OPEN, SESSION_LIST, SESSION_READ, SESSION_FORK, SESSION_DELETE,
        SESSION_UPDATE_METADATA, SESSION_SUBSCRIBE, SESSION_UNSUBSCRIBE, SESSION_EXPORT_METRICS,
        TURN_START, TURN_STEER, TURN_INTERRUPT,
        APPROVAL_RESPOND, QUESTION_ANSWER,
        SWARM_STATUS, SWARM_BOARD, SWARM_POST, SWARM_CLOSE,
        CONFIG_GET, CONFIG_SET_OPTION, CONFIG_SET_MODEL, CONFIG_CONNECT, CONFIG_RELOAD, CONFIG_FETCH_MODELS,
    )
}

/** Client-to-server canonical JSON-RPC notifications. */
@ExperimentalAppServerApi
object ClientNotifications {
    val INITIALIZED = NotificationMethod("initialized", Empty.serializer())
    val all: List<NotificationMethod<*>> = listOf(INITIALIZED)
}

/** Server-to-client canonical JSON-RPC requests routed exclusively to subscribed interactive connections. */
@ExperimentalAppServerApi
object ServerRequests {
    val APPROVAL_REQUEST = RequestMethod("approval/request", ApprovalRequestParams.serializer(), ApprovalRespondParams.serializer())
    val all: List<RequestMethod<*, *>> = listOf(APPROVAL_REQUEST)
}

/** Server-to-client canonical JSON-RPC notifications across Channel A (durable) and Channel B (provisional). */
@ExperimentalAppServerApi
object ServerNotifications {
    val SESSION_LIST_CHANGED = NotificationMethod("session/list/changed", SessionListChangedNotification.serializer())
    val SESSION_SUMMARY_UPDATED = NotificationMethod("session/summary/updated", SessionSummaryUpdatedNotification.serializer())
    val SESSION_EXTENSION_EVENT = NotificationMethod("session/extensionEvent", SessionExtensionEventNotification.serializer())
    val SESSION_SUBAGENT_EVENT = NotificationMethod("session/subagentEvent", SubagentEventNotification.serializer())
    val SESSION_RESYNC_REQUIRED = NotificationMethod("session/resyncRequired", SessionResyncRequiredNotification.serializer())

    val TURN_STARTED = NotificationMethod("turn/started", TurnStartedNotification.serializer())
    val TURN_COMPLETED = NotificationMethod("turn/completed", TurnCompletedNotification.serializer())
    val TURN_FAILED = NotificationMethod("turn/failed", TurnFailedNotification.serializer())

    val ITEM_STARTED = NotificationMethod("item/started", ItemNotification.serializer())
    val ITEM_DELTA = NotificationMethod("item/delta", ItemDeltaNotification.serializer())
    val ITEM_UPDATED = NotificationMethod("item/updated", ItemNotification.serializer())
    val ITEM_COMPLETED = NotificationMethod("item/completed", ItemNotification.serializer())
    val ITEM_INVALIDATED = NotificationMethod("item/invalidated", ItemInvalidatedNotification.serializer())

    val USAGE_UPDATED = NotificationMethod("usage/updated", UsageUpdatedNotification.serializer())
    val APPROVAL_RESOLVED = NotificationMethod("approval/resolved", ApprovalResolvedNotification.serializer())
    val QUESTION_ASKED = NotificationMethod("question/asked", QuestionAskedNotification.serializer())
    val CONFIG_CHANGED = NotificationMethod("config/changed", ConfigChangedNotification.serializer())
    val BOARD_UPDATED = NotificationMethod("board/updated", BoardUpdatedNotification.serializer())
    val SWARM_ROSTER_CHANGED = NotificationMethod("swarm/rosterChanged", SwarmRosterChangedNotification.serializer())

    val all: List<NotificationMethod<*>> = listOf(
        SESSION_LIST_CHANGED, SESSION_SUMMARY_UPDATED, SESSION_EXTENSION_EVENT,
        SESSION_SUBAGENT_EVENT, SESSION_RESYNC_REQUIRED,
        TURN_STARTED, TURN_COMPLETED, TURN_FAILED,
        ITEM_STARTED, ITEM_DELTA, ITEM_UPDATED, ITEM_COMPLETED, ITEM_INVALIDATED,
        USAGE_UPDATED, APPROVAL_RESOLVED, QUESTION_ASKED, CONFIG_CHANGED,
        BOARD_UPDATED, SWARM_ROSTER_CHANGED,
    )
}

/**
 * Every canonical method of the app server's protocol (core `session/...`, `turn/...`, `config/...`, and host extension
 * namespaces). Zero legacy thread aliases; tests enforce exact parity with all `RequestMethod`/`NotificationMethod`
 * definitions.
 */
@OptIn(ExperimentalAppServerApi::class)
object AppServerMethods {
    val all: List<ProtocolMethod> = buildList {
        ClientRequests.all.forEach { add(request(it)) }
        listOf(
            InteractionRequests.RESPOND,
            CapabilityRequests.SET_BASIC_TOOL, CapabilityRequests.SET_ANDROID_USE,
            CapabilityRequests.SET_SKILL, CapabilityRequests.SKILL_TEXT, CapabilityRequests.CHECK_SKILL,
            CapabilityRequests.SAVE_SKILL, CapabilityRequests.DELETE_SKILL,
            CapabilityRequests.SET_SUBAGENTS, CapabilityRequests.SET_SUBAGENT_KIND,
            CapabilityRequests.SET_SUBAGENT_TOOLS, CapabilityRequests.RESET_SUBAGENT_TOOLS, CapabilityRequests.SUBAGENT_KIND_TEXT,
            McpRequests.STATUS, McpRequests.TOOLS,
            FileRequests.MOUNTS, FileRequests.LIST, FileRequests.READ,
            PageRequests.READ, PictureRequests.READ,
            ImageModelRequests.READ, ImageModelRequests.SAVE, ImageModelRequests.MODELS, ImageModelRequests.TRY,
            MemoryRequests.SET_ENABLED, MemoryRequests.WRITE, MemoryRequests.DELETE, MemoryRequests.CLEAR, MemoryRequests.LESSONS,
            ModelSettingsRequests.MODELS_READ, ModelSettingsRequests.MODELS_SAVE,
            ModelSettingsRequests.LOOKUP_READ, ModelSettingsRequests.LOOKUP_SET_SEARCH_API, ModelSettingsRequests.LOOKUP_SET_FETCH_FALLBACK,
            PreferenceRequests.SET_SESSION_POLICY,
            FeatureRequests.A2A_CLIENT_SET_ENABLED, FeatureRequests.A2A_CLIENT_SET_SPEAK_EXTERNAL,
            FeatureRequests.A2A_CLIENT_SEND, FeatureRequests.A2A_CLIENT_STEER, FeatureRequests.A2A_CLIENT_ANSWER,
            FeatureRequests.A2A_CLIENT_CANCEL, FeatureRequests.A2A_CLIENT_NEW_CONVERSATION,
            FeatureRequests.PLAN_SET_ENABLED, FeatureRequests.PLAN_DELETE, FeatureRequests.PLAN_CREATE,
            FeatureRequests.APP_IN_FRONT, FeatureRequests.LANGUAGE_CHANGED, FeatureRequests.MCP_TOOLS_CHANGED,
            SettingsRequests.MODEL_SELECT, SettingsRequests.RUN_SET,
            SettingsRequests.PROVIDER_SAVE, SettingsRequests.PROVIDER_CREATE, SettingsRequests.PROVIDER_DELETE,
            SettingsRequests.PROVIDER_FETCH_MODELS, SettingsRequests.PROVIDER_SAVE_MODELS,
            SettingsRequests.MCP_SET_ENABLED, SettingsRequests.MCP_SAVE, SettingsRequests.MCP_DELETE,
            SettingsRequests.A2A_PROFILE_SET_ENABLED, SettingsRequests.A2A_PROFILE_SAVE, SettingsRequests.A2A_PROFILE_DELETE,
            SettingsRequests.A2A_SERVER_TOKEN,
            SettingsRequests.WORKSPACE_SELECT, SettingsRequests.WORKSPACE_CLEAR, SettingsRequests.WORKSPACE_UNAVAILABLE,
            SettingsRequests.DATA_CLEAR,
            SettingsRequests.TRAJECTORY_REFRESH, SettingsRequests.TRAJECTORY_LOAD_OLDER,
            SettingsRequests.TRAJECTORY_LOAD_RUN, SettingsRequests.TRAJECTORY_RAW,
            UsageRequests.READ, UsageRequests.SET_PRICE, UsageRequests.SET_RATE, UsageRequests.SYNC_PRICES,
            ServiceRequests.LIST, ServiceRequests.BALANCE, ServiceRequests.CHECKED, ServiceRequests.CHECK,
            PluginRequests.LIST, PluginRequests.SET, PluginRequests.INSTALL, PluginRequests.CONFIRM, PluginRequests.REMOVE,
        ).forEach { add(request(it)) }
        ClientNotifications.all.forEach { add(clientNotification(it)) }
        add(clientNotification(PresentationReports.STATE))
        ServerRequests.all.forEach { add(serverRequest(it)) }
        listOf(
            PresentationRequests.ENSURE_RUNNING, PresentationRequests.START, PresentationRequests.CARD, PresentationRequests.WAKE,
            PresentationRequests.ANDROID_USE_BEGIN, PresentationRequests.ANDROID_USE_POINT,
            PresentationRequests.ANDROID_USE_DRAG, PresentationRequests.ANDROID_USE_HIDE,
        ).forEach { add(serverRequest(it)) }
        ServerNotifications.all.forEach { add(serverNotification(it)) }
        listOf(
            PluginNotifications.FEATURES,
            InteractionNotifications.REQUESTED, InteractionNotifications.RESOLVED,
            PresentationNotifications.PLAN_DUE, PresentationNotifications.PLAN_RAN, PresentationNotifications.ANDROID_USE_REVEAL,
        ).forEach { add(serverNotification(it)) }
    }
}

fun request(method: RequestMethod<*, *>) = ProtocolMethod(method.name, MethodKind.CLIENT_REQUEST, method.params, method.result)

fun clientNotification(method: NotificationMethod<*>) = ProtocolMethod(method.name, MethodKind.CLIENT_NOTIFICATION, method.params)

fun serverRequest(method: RequestMethod<*, *>) = ProtocolMethod(method.name, MethodKind.SERVER_REQUEST, method.params, method.result)

fun serverNotification(method: NotificationMethod<*>) = ProtocolMethod(method.name, MethodKind.SERVER_NOTIFICATION, method.params)
