package cc.noharry.agent.kit.swarm

import cc.noharry.agent.kit.board.BoardClaimResult
import cc.noharry.agent.kit.board.BoardMutationResult
import cc.noharry.agent.kit.board.BoardTaskStatus
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.subagent.AgentPresets
import cc.noharry.agent.kit.subagent.AgentProfileLoader
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Pure-KMP Ring-2 [ToolProvider] exposing Antigravity-style swarm collaboration tools:
 * `swarm_add`, `swarm_status`, `swarm_close`, `post_message`, `read_board`, `swarm_wait`,
 * `board_task_create`, `board_task_claim`, and `board_task_update`.
 */
@ExperimentalAgentRuntimeApi
class SwarmToolProvider(
    private val coordinator: SwarmCoordinator,
    private val store: SessionStore,
    override val providerId: String = DEFAULT_PROVIDER_ID,
    private val authorizationSupplier: (suspend (TreeId, SessionId, AgentPreset) -> String?)? = null,
    private val authorizationProvider: (suspend (SwarmAuthorizationRequest) -> String?)? = null,
) : ToolProvider {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe(64)

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = DESCRIPTORS

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return fail("INVALID_ARGUMENTS", "Tool arguments must be a JSON object.")
        val callerSession = SessionId(context.sessionId)
        val treeId = store.getSummary(callerSession, includeDeleted = false)?.treeId
            ?: return fail("SESSION_NOT_FOUND", "Unknown session '${callerSession.value}'.")
        return try {
            dispatch(toolName, args, treeId, callerSession, context)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            fail("SWARM_TOOL_ERROR", err.message ?: err::class.simpleName ?: "Swarm error")
        }
    }

    private suspend fun dispatch(
        toolName: String, args: JsonObject, treeId: TreeId, caller: SessionId, ctx: ToolCallContext,
    ): ToolCallResult = when (toolName) {
        TOOL_SWARM_ADD -> handleSwarmAdd(treeId, caller, ctx, args)
        TOOL_SWARM_STATUS -> handleSwarmStatus(treeId)
        TOOL_SWARM_CLOSE -> handleSwarmClose(treeId, args)
        TOOL_POST_MESSAGE -> handlePostMessage(treeId, caller, args)
        TOOL_READ_BOARD -> handleReadBoard(treeId, caller, args)
        TOOL_SWARM_WAIT -> handleSwarmWait(treeId, caller, ctx, args)
        TOOL_TASK_CREATE -> handleTaskCreate(treeId, caller, args)
        TOOL_TASK_CLAIM -> handleTaskClaim(treeId, caller, args)
        TOOL_TASK_UPDATE -> handleTaskUpdate(treeId, caller, args)
        else -> fail("UNKNOWN_TOOL", "Unknown swarm tool '$toolName'.")
    }

    private suspend fun handleSwarmAdd(treeId: TreeId, caller: SessionId, ctx: ToolCallContext, args: JsonObject): ToolCallResult {
        val name = args.str("name") ?: return fail("MISSING_NAME", "'name' is required.")
        val brief = args.str("brief") ?: return fail("MISSING_BRIEF", "'brief' is required.")
        val preset = args.str("preset")?.let {
            AgentPresets.parsePreset(it) ?: return fail("INVALID_PRESET", "Unsupported preset '$it'.")
        } ?: AgentPreset.WORKER
        val userMd = args.str("user_profile")
        val projectMd = args.str("project_profile")
        val resolvedPolicy = AgentProfileLoader.resolveProfile(preset, userMd, projectMd, coordinator.config.hostProfileCeiling)
        val callerTurnId = ctx.turnId ?: ctx.requestId.takeIf(String::isNotBlank)?.let(::TurnId)
        val authJson = if (authorizationProvider != null) {
            authorizationProvider.invoke(SwarmAuthorizationRequest(treeId, caller, callerTurnId, preset, resolvedPolicy))
        } else {
            authorizationSupplier?.invoke(treeId, caller, preset)
        }
        val spec = SwarmMemberSpec(
            name = name, preset = preset, brief = brief, workspaceId = args.str("workspace"),
            userProfileMarkdown = userMd, projectProfileMarkdown = projectMd, authorizationJson = authJson,
        )
        val status = coordinator.addMember(treeId, caller, spec)
        val payload = buildJsonObject {
            put("ok", true); put("member_id", status.memberId); put("name", status.name)
            put("preset", status.preset.name); put("session_id", status.sessionId); put("state", status.state.name)
            status.workspaceId?.let { put("workspace_id", it) }
        }.toString()
        return ToolCallResult(true, payload)
    }

    private suspend fun handleSwarmStatus(treeId: TreeId): ToolCallResult {
        val st = coordinator.status(treeId)
        val payload = buildJsonObject {
            put("ok", true); put("tree_id", st.treeId); put("head_seq", st.headSeq)
            put("active_running", st.activeRunningCount); put("parked", st.parkedCount)
            put("open_tasks", st.openTaskCount); put("stalled", st.stalled)
            st.stallReason?.let { put("stall_reason", it) }
            put("members", buildJsonArray {
                st.members.forEach { m ->
                    add(buildJsonObject {
                        put("member_id", m.memberId); put("name", m.name); put("preset", m.preset.name)
                        put("session_id", m.sessionId); put("state", m.state.name); put("generation", m.generation)
                        m.parkedSinceSeq?.let { put("parked_since_seq", it) }
                    })
                }
            })
        }.toString()
        return ToolCallResult(true, payload)
    }

    private suspend fun handleSwarmClose(treeId: TreeId, args: JsonObject): ToolCallResult {
        val target = args.str("name") ?: args.str("member_id") ?: return fail("MISSING_TARGET", "'name' is required.")
        val closed = coordinator.closeMember(treeId, target, args.str("reason") ?: "closed")
        return if (closed) {
            ToolCallResult(true, buildJsonObject { put("ok", true); put("closed", target) }.toString())
        } else {
            fail("MEMBER_NOT_FOUND", "Swarm member '$target' not found.")
        }
    }

    private suspend fun handlePostMessage(treeId: TreeId, caller: SessionId, args: JsonObject): ToolCallResult {
        val text = args.str("text") ?: args.str("body") ?: return fail("MISSING_TEXT", "'text' is required.")
        return when (val res = coordinator.postMessage(treeId, caller, text, directedTo = args.str("directed_to"))) {
            is BoardMutationResult.Applied -> ToolCallResult(
                true,
                buildJsonObject { put("ok", true); put("seq", res.assignedSeq) }.toString(),
            )
            is BoardMutationResult.Rejected -> fail(res.code, res.reason)
        }
    }

    private suspend fun handleReadBoard(treeId: TreeId, caller: SessionId, args: JsonObject): ToolCallResult {
        val snap = coordinator.board.snapshot(treeId)
        val callerMemberId = snap.memberBySessionId(caller.value)?.memberId
            ?: if (caller.value == treeId.value) "coordinator" else caller.value
        val seqs = (args["seqs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull }
        val msgs = if (!seqs.isNullOrEmpty()) {
            snap.messagesBySeqs(callerMemberId, seqs)
        } else {
            snap.visibleMessagesFor(callerMemberId, args.long("since") ?: 0L, (args.int("limit") ?: 20).coerceIn(1, 100))
        }
        val payload = buildJsonObject {
            put("ok", true); put("head_seq", snap.headSeq)
            put("messages", buildJsonArray {
                msgs.forEach { m ->
                    add(buildJsonObject {
                        put("seq", m.seq); put("from", m.fromName); put("from_member_id", m.fromMemberId)
                        put("mentions", buildJsonArray { m.mentions.forEach { add(JsonPrimitive(it)) } })
                        put("broadcast_all", m.broadcastAll); m.directedTo?.let { put("directed_to", it) }
                        put("text", m.body)
                    })
                }
            })
        }.toString()
        return ToolCallResult(true, payload)
    }

    private suspend fun handleSwarmWait(
        treeId: TreeId, caller: SessionId, ctx: ToolCallContext, args: JsonObject,
    ): ToolCallResult {
        val sinceSeq = args.long("since_seq") ?: args.long("since")
        val mentionsOnly = args.bool("mentions_only") ?: coordinator.config.defaultMentionsOnly
        val turnId = ctx.turnId ?: ctx.requestId.takeIf(String::isNotBlank)?.let(::TurnId)
        val parked = coordinator.parkMember(treeId, caller, sinceSeq, mentionsOnly, turnId)
        val json = buildJsonObject {
            put("ok", true); put("parked", true); put("member_id", parked.memberId)
            put("generation", parked.generation); put("since_seq", parked.parkedSinceSeq)
            put("mentions_only", parked.mentionsOnly); put("has_immediate_unread", parked.hasImmediateUnread)
        }.toString()
        return ToolCallResult(
            success = true,
            resultJson = json,
            proposeTurnCompletion = true,
            proposedCompletionText = "Parked on swarm board at seq #${parked.parkedSinceSeq} (generation=${parked.generation}).",
        )
    }

    private suspend fun handleTaskCreate(treeId: TreeId, caller: SessionId, args: JsonObject): ToolCallResult {
        val taskId = args.str("task_id") ?: return fail("MISSING_TASK_ID", "'task_id' is required.")
        val title = args.str("title") ?: return fail("MISSING_TITLE", "'title' is required.")
        val actor = resolveActorName(treeId, caller)
        return when (val r = coordinator.board.createTask(treeId, taskId, title, args.str("description").orEmpty(), actor)) {
            is BoardMutationResult.Applied -> ToolCallResult(true, buildJsonObject { put("ok", true); put("task_id", taskId); put("head_seq", r.headSeq) }.toString())
            is BoardMutationResult.Rejected -> fail(r.code, r.reason)
        }
    }

    private suspend fun handleTaskClaim(treeId: TreeId, caller: SessionId, args: JsonObject): ToolCallResult {
        val taskId = args.str("task_id") ?: return fail("MISSING_TASK_ID", "'task_id' is required.")
        val version = args.long("expected_version") ?: 1L
        val actor = resolveActorName(treeId, caller)
        return when (val r = coordinator.board.claimTask(treeId, taskId, actor, version)) {
            is BoardClaimResult.Claimed -> ToolCallResult(true, buildJsonObject { put("ok", true); put("task_id", taskId); put("assignee", actor); put("version", r.task.version) }.toString())
            is BoardClaimResult.AlreadyClaimed -> fail(r.code, "Task '$taskId' already claimed by '${r.currentAssignee}'.")
            is BoardClaimResult.VersionConflict -> fail(r.code, "Task '$taskId' version conflict: expected ${r.expectedVersion}, actual ${r.currentVersion}.")
            is BoardClaimResult.NotFound -> fail(r.code, "Task '$taskId' not found.")
            is BoardClaimResult.CommitFailed -> fail("BOARD_COMMIT_FAILED", r.reason)
        }
    }

    private suspend fun handleTaskUpdate(treeId: TreeId, caller: SessionId, args: JsonObject): ToolCallResult {
        val taskId = args.str("task_id") ?: return fail("MISSING_TASK_ID", "'task_id' is required.")
        val version = args.long("expected_version") ?: return fail("MISSING_VERSION", "'expected_version' is required.")
        val status = args.str("status")?.let { runCatching { BoardTaskStatus.valueOf(it.uppercase()) }.getOrNull() ?: return fail("INVALID_STATUS", "Unknown status '$it'.") }
        val actor = resolveActorName(treeId, caller)
        return when (val r = coordinator.board.updateTask(treeId, taskId, actor, version, status, args.str("notes"), args.str("assignee"), args.bool("clear_assignee") ?: false)) {
            is BoardMutationResult.Applied -> ToolCallResult(true, buildJsonObject { put("ok", true); put("task_id", taskId); put("head_seq", r.headSeq) }.toString())
            is BoardMutationResult.Rejected -> fail(r.code, r.reason)
        }
    }

    private suspend fun resolveActorName(treeId: TreeId, caller: SessionId): String =
        coordinator.board.snapshot(treeId).memberBySessionId(caller.value)?.name ?: caller.value

    private fun fail(code: String, message: String): ToolCallResult =
        ToolCallResult(false, buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString())

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull

    companion object {
        const val DEFAULT_PROVIDER_ID: String = "swarm"
        const val TOOL_SWARM_ADD = "swarm_add"
        const val TOOL_SWARM_STATUS = "swarm_status"
        const val TOOL_SWARM_CLOSE = "swarm_close"
        const val TOOL_POST_MESSAGE = "post_message"
        const val TOOL_READ_BOARD = "read_board"
        const val TOOL_SWARM_WAIT = "swarm_wait"
        const val TOOL_TASK_CREATE = "board_task_create"
        const val TOOL_TASK_CLAIM = "board_task_claim"
        const val TOOL_TASK_UPDATE = "board_task_update"

        private val DESCRIPTORS: List<ToolDescriptor> = listOf(
            ToolDescriptor(TOOL_SWARM_ADD, "Add a persistent member to the swarm roster.", """{"type":"object","properties":{"name":{"type":"string"},"preset":{"type":"string","enum":["explorer","worker","verifier"]},"brief":{"type":"string"},"workspace":{"type":"string"}},"required":["name","brief"]}""", effectKind = "MUTATING"),
            ToolDescriptor(TOOL_SWARM_STATUS, "Read the swarm roster, member states, and stall status.", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"),
            ToolDescriptor(TOOL_SWARM_CLOSE, "Close a swarm member permanently.", """{"type":"object","properties":{"name":{"type":"string"},"reason":{"type":"string"}},"required":["name"]}""", effectKind = "MUTATING"),
            ToolDescriptor(TOOL_POST_MESSAGE, "Post a message to the shared swarm board (supports @name and @all).", """{"type":"object","properties":{"text":{"type":"string"},"directed_to":{"type":"string"}},"required":["text"]}""", effectKind = "MUTATING"),
            ToolDescriptor(TOOL_READ_BOARD, "Read visible messages from the shared swarm board.", """{"type":"object","properties":{"since":{"type":"integer"},"seqs":{"type":"array","items":{"type":"integer"}},"limit":{"type":"integer"}}}""", effectKind = "READ_ONLY"),
            ToolDescriptor(TOOL_SWARM_WAIT, "Park this swarm member until a matching board message arrives.", """{"type":"object","properties":{"since_seq":{"type":"integer"},"mentions_only":{"type":"boolean"}}}""", effectKind = "READ_ONLY"),
            ToolDescriptor(TOOL_TASK_CREATE, "Create a shared task on the swarm board.", """{"type":"object","properties":{"task_id":{"type":"string"},"title":{"type":"string"},"description":{"type":"string"}},"required":["task_id","title"]}""", effectKind = "MUTATING"),
            ToolDescriptor(TOOL_TASK_CLAIM, "Atomically claim an open task on the swarm board.", """{"type":"object","properties":{"task_id":{"type":"string"},"expected_version":{"type":"integer"}},"required":["task_id"]}""", effectKind = "MUTATING"),
            ToolDescriptor(TOOL_TASK_UPDATE, "Update status or notes on a board task.", """{"type":"object","properties":{"task_id":{"type":"string"},"expected_version":{"type":"integer"},"status":{"type":"string"},"notes":{"type":"string"},"clear_assignee":{"type":"boolean"}},"required":["task_id","expected_version"]}""", effectKind = "MUTATING"),
        )
    }
}
