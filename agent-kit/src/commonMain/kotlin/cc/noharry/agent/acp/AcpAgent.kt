@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.acp

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the agent tells a client about itself and how its sessions start. [sessionOptions] gives a new session
 * its defaults from the client's working directory (the model, workspace id, instructions, approval policy).
 */
@ExperimentalAgentRuntimeApi
data class AcpAgentConfig(
    val name: String = "agent",
    val title: String? = null,
    val version: String = "0",
    val sessionOptions: (cwd: String) -> SessionOptions = { SessionOptions() },
    val turnBinding: (sessionId: SessionId) -> TurnExecutionBinding? = { null },
    /** Whether clients may send images; off for a model that takes none. */
    val imagePrompts: Boolean = true,
    val messages: AcpAgentMessages = AcpAgentMessages(),
)

/** The words a client shows for the agent's choices: English unless the host words them in its own language. */
@ExperimentalAgentRuntimeApi
data class AcpAgentMessages(
    val allowOnce: String = "Allow",
    val allowAlways: String = "Always allow",
    val reject: String = "Reject",
    val search: String = "Search",
    val modeAsk: String = "Ask",
    val modeRemember: String = "Ask once",
    val modeApproveAll: String = "Approve all",
    val modeDenyAll: String = "Deny all",
)

/**
 * Serves [runtime]'s sessions over the Agent Client Protocol (protocol version 1), so an editor or any other ACP
 * client can drive them: a session maps to an [AgentSession], a prompt is a turn, the turn's items go out as
 * `session/update`, an approval is a `session/request_permission`, and the session modes are the approval policies.
 * A call marked `alwaysAsk` requests permission without the "always" option.
 *
 * The client's file system, terminals and MCP servers are not used: the agent works with the runtime's own workspace
 * and tools. Audio prompts are refused. Because ACP `session/update` notifications are append-only, attempt-scoped
 * provisional text deltas (`TurnEvent.ItemDelta.attemptId != null`) are held until item completion so invalidated
 * retry attempts are never concatenated into the client stream.
 */
@ExperimentalAgentRuntimeApi
class AcpAgent(private val runtime: AgentRuntime, private val config: AcpAgentConfig = AcpAgentConfig()) {
    /** Serves one connection until the client closes it; turns still running then are interrupted. */
    suspend fun serve(transport: AcpTransport): Unit = coroutineScope {
        val serving = AcpServing(runtime, config, AcpConnection(transport), this)
        try {
            while (true) {
                val line = transport.receive() ?: break
                if (line.isNotBlank()) serving.accept(line)
            }
        } finally {
            serving.connection.closed()
            coroutineContext.job.cancelChildren()
            runCatching { transport.close() }
        }
    }

    /** Serves the process's standard input and output, as an editor that starts the agent expects. */
    suspend fun serveStdio(): Unit = serve(platformStdioAcpTransport())
}

/** One connection's sessions and requests. */
internal class AcpServing(
    private val runtime: AgentRuntime,
    private val config: AcpAgentConfig,
    val connection: AcpConnection,
    private val scope: CoroutineScope,
) {
    private val sessions = AcpAtomicMap<String, AgentSession>()
    private val sessionModes = AcpAtomicMap<String, ApprovalPolicy>()
    private val activeHandles = AcpAtomicMap<String, TurnHandle>()
    private val promptTracker = PromptCancelTracker()

    suspend fun accept(line: String) {
        val message = try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return connection.fail(JsonNull, PARSE_ERROR, "Not a JSON object")
        val method = message.text("method") ?: return connection.resolve(message)
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        val id = message["id"].orNull()
        if (id == null) return notified(method, params)
        if (method == "session/prompt") params.text("sessionId")?.let { promptTracker.onPromptAccepted(it) }
        scope.launch { answer(id, method, params) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun notified(method: String, params: JsonObject) {
        if (method != "session/cancel") return
        val id = params.text("sessionId") ?: return
        promptTracker.onCancelRequested(id)
        try {
            activeHandles[id]?.interrupt()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    private suspend fun answer(id: JsonElement, method: String, params: JsonObject) {
        try {
            connection.respond(id, handle(method, params))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: AcpError) {
            connection.fail(id, error.code, error.message)
        } catch (error: Exception) {
            connection.fail(id, INTERNAL_ERROR, error.message ?: error::class.simpleName ?: "Exception")
        }
    }

    private suspend fun handle(method: String, params: JsonObject): JsonObject = when (method) {
        "initialize" -> initialize()
        "authenticate" -> JsonObject(emptyMap())
        "session/new" -> newSession(params)
        "session/load" -> loadSession(params)
        "session/prompt" -> prompt(params)
        "session/set_mode" -> setMode(params)
        else -> throw AcpError(METHOD_NOT_FOUND, "Unknown method: $method")
    }

    private fun initialize(): JsonObject = buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION)
        put("agentCapabilities", buildJsonObject {
            put("loadSession", true)
            put("promptCapabilities", buildJsonObject { put("image", config.imagePrompts); put("audio", false); put("embeddedContext", true) })
        })
        put("agentInfo", buildJsonObject {
            put("name", config.name); config.title?.let { put("title", it) }; put("version", config.version)
        })
        put("authMethods", JsonArray(emptyList()))
    }

    private suspend fun newSession(params: JsonObject): JsonObject {
        val options = config.sessionOptions(params.text("cwd").orEmpty())
        val session = runtime.createSession(options)
        val id = session.id.value
        val policy = options.approvalPolicy ?: ApprovalPolicy.ASK
        sessions[id] = session
        sessionModes[id] = policy
        return buildJsonObject {
            put("sessionId", id)
            put("modes", modes(policy))
        }
    }

    private suspend fun loadSession(params: JsonObject): JsonObject {
        val id = params.requireText("sessionId")
        val session = try {
            runtime.openSession(SessionId(id))
        } catch (_: NoSuchElementException) {
            throw AcpError(RESOURCE_NOT_FOUND, "No session $id")
        } catch (_: IllegalArgumentException) {
            throw AcpError(RESOURCE_NOT_FOUND, "No session $id")
        }
        sessions[id] = session
        if (!sessionModes.containsKey(id)) sessionModes[id] = ApprovalPolicy.ASK
        val history = AcpTurn(connection, id, config.messages, scope)
        session.snapshot().items.forEach { history.replay(it) }
        return JsonObject(emptyMap())
    }

    private suspend fun prompt(params: JsonObject): JsonObject {
        val id = params.requireText("sessionId")
        try {
            return runPrompt(id, params)
        } finally {
            promptTracker.onPromptFinished(id)
        }
    }

    private suspend fun runPrompt(id: String, params: JsonObject): JsonObject {
        val session = sessions[id] ?: throw AcpError(INVALID_PARAMS, "Unknown session $id: create or load it first")
        val input = promptInput(params["prompt"] as? JsonArray ?: throw AcpError(INVALID_PARAMS, "prompt is required"))
        val turnOptions = TurnOptions(approvalPolicy = sessionModes[id])
        val handle = session.startTurn(input, turnOptions, config.turnBinding(session.id))
        activeHandles[id] = handle
        val turn = AcpTurn(connection, id, config.messages, scope)
        var status = TurnStatus.FAILED
        var error: TurnError? = null
        try {
            handle.events.collect { event ->
                if (event is TurnEvent.TurnStarted && promptTracker.consumeCancel(id)) handle.interrupt()
                turn.on(event)
                if (event is TurnEvent.TurnCompleted) { status = event.result.status; error = event.result.error }
                if (event is TurnEvent.TurnFailed) error = event.error
            }
        } finally {
            activeHandles.remove(id)
        }
        return buildJsonObject { put("stopReason", stopReason(status, error)) }
    }

    private fun stopReason(status: TurnStatus, error: TurnError?): String = when {
        status == TurnStatus.INTERRUPTED -> "cancelled"
        status == TurnStatus.COMPLETED || status == TurnStatus.WAITING_FOR_ANSWER -> "end_turn"
        error?.code == LOOP_BUDGET_CODE -> "max_turn_requests"
        else -> throw AcpError(INTERNAL_ERROR, listOfNotNull(error?.code, error?.message).joinToString(": ").ifEmpty { "The turn failed" })
    }

    private fun setMode(params: JsonObject): JsonObject {
        val id = params.requireText("sessionId")
        val mode = params.requireText("modeId")
        val policy = ApprovalPolicy.entries.firstOrNull { it.modeId() == mode } ?: throw AcpError(INVALID_PARAMS, "Unknown mode $mode")
        if (!sessions.containsKey(id)) throw AcpError(INVALID_PARAMS, "Unknown session $id: create or load it first")
        sessionModes[id] = policy
        return JsonObject(emptyMap())
    }

    private fun modes(current: ApprovalPolicy): JsonObject = buildJsonObject {
        put("currentModeId", current.modeId())
        put("availableModes", buildJsonArray {
            ApprovalPolicy.entries.forEach { policy ->
                add(buildJsonObject { put("id", policy.modeId()); put("name", policy.label()) })
            }
        })
    }

    private fun ApprovalPolicy.modeId(): String = name.lowercase()

    private fun ApprovalPolicy.label(): String = when (this) {
        ApprovalPolicy.ASK -> config.messages.modeAsk
        ApprovalPolicy.REMEMBER -> config.messages.modeRemember
        ApprovalPolicy.APPROVE_ALL -> config.messages.modeApproveAll
        ApprovalPolicy.DENY_ALL -> config.messages.modeDenyAll
    }

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val LOOP_BUDGET_CODE = "MODEL_LOOP_BUDGET_EXCEEDED"
    }
}
