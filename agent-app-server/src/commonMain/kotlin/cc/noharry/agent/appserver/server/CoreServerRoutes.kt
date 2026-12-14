package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.CapabilityRequests
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.DataClearResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.InteractionRequests
import cc.noharry.agent.appserver.protocol.ModelListResult
import cc.noharry.agent.appserver.protocol.PictureRequests
import cc.noharry.agent.appserver.protocol.PreferenceRequests
import cc.noharry.agent.appserver.protocol.ProviderCreateResult
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TextResult
import cc.noharry.agent.appserver.protocol.ThreadListResult
import cc.noharry.agent.appserver.protocol.ThreadStartResult
import cc.noharry.agent.appserver.protocol.TrajectoryRaw
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.protocol.logText
import kotlinx.serialization.json.JsonElement

/**
 * Platform-neutral JSON-RPC request router backing [CoreServerHub] and Android's `ServerHub`.
 * Wires core thread/turn/approval/interaction/settings routes, static [modules], and dynamic plugin routes.
 */
internal class CoreServerRoutes(
    private val hub: CoreServerHub,
    modules: List<RouteModule>,
    includeSubagents: Boolean = false,
    private val dynamicRoute: (String) -> PluginRoute? = { null },
    private val pluginOverridesBuiltIn: (String) -> Boolean = { false },
    private val mapFetchModelsError: (Throwable) -> JsonRpcException? = { null },
) : RouteTable {
    private val routes = HashMap<String, PluginRoute>()

    init {
        threads()
        on(PictureRequests.READ) { hub.backend.readPicture(it.reference) }
        turns()
        interactions()
        models()
        connections()
        data()
        features()
        on(PreferenceRequests.SET_SESSION_POLICY) { done { hub.settings.setSessionPolicy(it) } }
        capabilities(includeSubagents)
        modules.forEach { module -> with(module) { install() } }
    }

    internal val methodNames: Set<String> get() = routes.keys

    suspend fun handle(request: JsonRpcRequest): JsonElement {
        val builtIn = routes[request.method]
        val dynamic = dynamicRoute(request.method)
        val handler = when {
            dynamic != null && (builtIn == null || pluginOverridesBuiltIn(request.method)) -> dynamic
            builtIn != null -> builtIn
            else -> throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, request.method)
        }
        return handler(request)
    }

    override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) {
        check(method.name !in routes) { "two routes for ${method.name}" }
        routes[method.name] = { request -> resultOf(method, block(request.paramsOf(method))) }
    }

    private fun threads() {
        val backend = hub.backend
        on(ClientRequests.THREAD_LIST) {
            if (hub.published == null) {
                backend.ready()
                hub.ensureStarted()
            }
            state().let { ThreadListResult(it.sessions, it.activeSessionId, it.sessionsLoading) }
        }
        on(ClientRequests.THREAD_START) { startThreadRoute() }
        on(ClientRequests.THREAD_SELECT) { params ->
            hub.requireReadableThread(params.threadId)
            backend.selectThread(params.threadId)
            backend.readTranscript(params.threadId)
        }
        on(ClientRequests.THREAD_DELETE) { done { backend.deleteThread(it.threadId) } }
        on(ClientRequests.THREAD_READ) { params ->
            hub.requireReadableThread(params.threadId)
            backend.readTranscript(params.threadId)
        }
        on(ClientRequests.THREAD_READ_OLDER) { params ->
            hub.requireReadableThread(params.threadId)
            if (params.limit !in 1..1000) throw invalid(hub.strings.invalidPageLimit)
            try {
                backend.readOlder(params.threadId, params.beforeItemId, params.limit)
            } catch (error: IllegalArgumentException) {
                throw invalid(error.message ?: hub.strings.invalidPageCursor)
            }
        }
    }

    private suspend fun startThreadRoute(): ThreadStartResult {
        val backend = hub.backend
        val previous = state().let { now -> now.activeSessionId.takeIf { id -> now.sessions.any { it.sessionId == id && it.turnCount > 0 } } }
        backend.startThread()
        val started = state().activeSessionId
        try {
            backend.awaitThreadStarted(started)
        } catch (failure: Throwable) {
            if (previous != null && state().activeSessionId == started) backend.selectThread(previous)
            throw failure
        }
        backend.readTranscript(started)
        return ThreadStartResult(started)
    }

    private fun turns() {
        val backend = hub.backend
        on(ClientRequests.TURN_START) { params ->
            if (params.text.isBlank()) throw invalid(hub.strings.emptyTurn)
            val other = params.threadId?.takeIf { it != state().activeSessionId }
            when {
                other == null -> turnAction { backend.startTurn(params.text) }
                state().sessions.none { it.sessionId == other } -> throw invalid("${hub.strings.threadNotFound} $other")
                params.focus -> turnAction {
                    backend.ensureTurnExecutionAvailable()
                    backend.selectThread(other)
                    backend.startTurn(params.text)
                }
                else -> turnAction { backend.startTurnIn(other, params.text) }
            }
        }
        on(ClientRequests.TURN_STEER) { params ->
            if (params.threadId != null && state().sessions.none { it.sessionId == params.threadId }) {
                throw invalid("${hub.strings.threadNotFound} ${params.threadId}")
            }
            turnAction { backend.steerIn(params.threadId, params.text) }
        }
        on(ClientRequests.TURN_INTERRUPT) { turnAction { backend.interrupt(it.threadId) } }
        on(ClientRequests.APPROVAL_RESPOND) { done { backend.respondApproval(it.pendingId, it.decision) } }
        on(SettingsRequests.QUESTION_ANSWER) { done { hub.settings.answerQuestion(it.question, it.text) } }
    }

    private fun interactions() {
        on(InteractionRequests.RESPOND) { params ->
            hub.interactions.respond(params)
            Empty
        }
    }

    private fun models() {
        val settings = hub.settings
        on(SettingsRequests.MODEL_SELECT) { done { settings.selectModel(it) } }
        on(SettingsRequests.RUN_SET) { done { settings.setRun(it) } }
        on(SettingsRequests.CONFIG_RELOAD) { done { settings.reloadConfig() } }
        on(SettingsRequests.PROVIDER_SAVE) { params ->
            settings.savedKeyMoves(params)?.let { refused ->
                throw JsonRpcException(JsonRpcErrorCodes.REJECTED, refused.logText(), findingData(refused))
            }
            done { settings.saveProvider(params) }
        }
        on(SettingsRequests.PROVIDER_CREATE) { ProviderCreateResult(settings.createProvider(it)) }
        on(SettingsRequests.PROVIDER_DELETE) { done { settings.deleteProvider(it.id) } }
        on(SettingsRequests.PROVIDER_FETCH_MODELS) { params ->
            val models = try {
                settings.fetchModels(params)
            } catch (failed: Throwable) {
                mapFetchModelsError(failed)?.let { throw it }
                throw failed
            }
            ModelListResult(models)
        }
        on(SettingsRequests.PROVIDER_SAVE_MODELS) { done { settings.saveProviderModels(it) } }
    }

    private fun connections() {
        val settings = hub.settings
        on(SettingsRequests.MCP_SET_ENABLED) { done { settings.setMcpEnabled(it.id, it.enabled) } }
        on(SettingsRequests.MCP_SAVE) { SaveResult(settings.saveMcp(it)) }
        on(SettingsRequests.MCP_DELETE) { done { settings.deleteMcp(it.id) } }
    }

    private fun data() {
        val settings = hub.settings
        on(SettingsRequests.WORKSPACE_SELECT) { done { settings.selectWorkspace(it.uri) } }
        on(SettingsRequests.WORKSPACE_CLEAR) { done { settings.clearWorkspace() } }
        on(SettingsRequests.WORKSPACE_UNAVAILABLE) { done { settings.reportWorkspaceUnavailable(it.text) } }
        on(SettingsRequests.DATA_CLEAR) { DataClearResult(settings.clearData(it.also.toSet())) }
        on(SettingsRequests.TRAJECTORY_REFRESH) { done { settings.refreshTrajectory() } }
        on(SettingsRequests.TRAJECTORY_LOAD_OLDER) { done { settings.loadOlderTrajectory() } }
        on(SettingsRequests.TRAJECTORY_LOAD_RUN) { done { settings.loadTrajectoryRun(it.id) } }
        on(SettingsRequests.TRAJECTORY_RAW) { TrajectoryRaw(settings.trajectoryRaw(it.sessionId, it.eventId)) }
    }

    private fun features() {
        val settings = hub.settings
        on(FeatureRequests.MCP_TOOLS_CHANGED) { done { settings.toolsChanged(it.ids) } }
        on(FeatureRequests.APP_IN_FRONT) { done { settings.appInFront(it.on) } }
    }

    private fun capabilities(includeSubagents: Boolean) {
        val settings = hub.settings
        on(CapabilityRequests.SET_BASIC_TOOL) { done { settings.setBasicTool(it.name, it.enabled) } }
        on(CapabilityRequests.SET_SKILL) { done { settings.setSkill(it.id, it.enabled) } }
        on(CapabilityRequests.SKILL_TEXT) { TextResult(settings.skillText(it.id)) }
        on(CapabilityRequests.CHECK_SKILL) { settings.checkSkill(it.text, it.editing) }
        on(CapabilityRequests.SAVE_SKILL) { SaveResult(settings.saveSkill(it.text, it.editing)) }
        on(CapabilityRequests.DELETE_SKILL) { done { settings.deleteSkill(it.id) } }
        if (includeSubagents) subagents()
    }

    private fun subagents() {
        val settings = hub.settings
        on(CapabilityRequests.SET_SUBAGENTS) { done { settings.setSubagents(it) } }
        on(CapabilityRequests.SET_SUBAGENT_KIND) { done { settings.setSubagentKind(it.id, it.enabled) } }
        on(CapabilityRequests.SET_SUBAGENT_TOOLS) { done { settings.setSubagentTools(it.id, it.tools, it.maxLookups) } }
        on(CapabilityRequests.RESET_SUBAGENT_TOOLS) { done { settings.resetSubagentTools(it.id) } }
        on(CapabilityRequests.SUBAGENT_KIND_TEXT) { TextResult(settings.subagentKindText(it.id)) }
    }

    private fun state(): ServerState = hub.published ?: ServerState()

    private inline fun done(block: () -> Unit): Empty {
        block()
        return Empty
    }

    private inline fun turnAction(block: () -> Unit): Empty = try {
        block()
        Empty
    } catch (unsupported: UnsupportedOperationException) {
        throw JsonRpcException(
            JsonRpcErrorCodes.METHOD_NOT_FOUND,
            unsupported.message ?: TURN_EXECUTION_NOT_CONFIGURED,
        )
    }

    private fun invalid(why: String) = JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, why)
}

internal fun findingData(finding: Finding): JsonElement = ProtocolJson.encodeToJsonElement(Finding.serializer(), finding)
