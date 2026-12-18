@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kit.subagent

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.TurnExecutionBinding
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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Pure-KMP Ring-2 [ToolProvider] exposing complete subagent lifecycle tools (`spawn_subagent`,
 * `await_subagent`, `steer_subagent`, `close_subagent`, `list_subagents`) over Ring-1 [SubagentHost],
 * enforcing [AgentPreset] capabilities, `maxDepth` (default 1, hard cap 2), and `maxConcurrentSubagents` (default 6).
 */
@ExperimentalAgentRuntimeApi
class SubagentToolProvider(
    private val host: SubagentHost,
    private val childBindingFactory: (suspend (
        parentSessionId: SessionId,
        parentTurnId: TurnId?,
        childSessionId: SessionId,
        childTurnId: TurnId,
    ) -> TurnExecutionBinding?)? = null,
    override val providerId: String = DEFAULT_PROVIDER_ID,
    private val maxDepthOverride: Int? = null,
    private val maxConcurrentOverride: Int? = null,
    private val presetBindingFactory: (suspend (
        parentSessionId: SessionId,
        parentTurnId: TurnId?,
        childSessionId: SessionId,
        childTurnId: TurnId,
        policy: AgentProfilePolicy,
    ) -> TurnExecutionBinding?)? = null,
    private val hostCeiling: AgentHostProfileCeiling = AgentHostProfileCeiling(),
) : ToolProvider {
    // High concurrency guarantees concurrent `await_subagent` calls never starve `spawn_subagent` permits.
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe(64)

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = DESCRIPTORS

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return failure("INVALID_ARGUMENTS", "Tool arguments must be a JSON object.")
        val parentSessionId = SessionId(context.sessionId)
        return when (toolName) {
            TOOL_SPAWN -> handleSpawn(parentSessionId, args, context)
            TOOL_AWAIT -> handleAwait(parentSessionId, args)
            TOOL_STEER -> handleSteer(parentSessionId, args)
            TOOL_CLOSE -> handleClose(parentSessionId, args)
            TOOL_LIST -> handleList(parentSessionId)
            else -> failure("UNKNOWN_TOOL", "Unknown subagent tool '$toolName'.")
        }
    }

    private suspend fun handleSpawn(
        parentSessionId: SessionId,
        args: JsonObject,
        context: ToolCallContext,
    ): ToolCallResult {
        val prompt = args.str("prompt") ?: return failure("MISSING_PROMPT", "'prompt' is required.")
        val preset = args.str("preset")?.let {
            AgentPresets.parsePreset(it) ?: return failure("INVALID_PRESET", "Unsupported preset '$it'. Expected explorer, worker, or verifier.")
        } ?: AgentPreset.WORKER
        checkSpawnLimits(parentSessionId)?.let { return it }
        val policy = AgentProfileLoader.resolveProfile(preset, hostCeiling = hostCeiling)
        val callId = context.operationId.takeIf(String::isNotBlank) ?: context.requestId.ifBlank { "subagent-call" }
        val parentTurnId = context.turnId ?: context.requestId.takeIf(String::isNotBlank)?.let(::TurnId)
        val effectiveFactory: (suspend (SessionId, TurnId?, SessionId, TurnId) -> TurnExecutionBinding?)? = when {
            presetBindingFactory != null -> { p, pt, c, ct -> presetBindingFactory.invoke(p, pt, c, ct, policy) }
            childBindingFactory != null -> childBindingFactory
            else -> null
        }
        val outcome = try {
            host.spawnSubagent(parentSessionId, callId, prompt, args.str("label"), parentTurnId = parentTurnId, bindingFactory = effectiveFactory)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            return failure("SUBAGENT_SPAWN_FAILED", err.message ?: err::class.simpleName ?: "Spawn failed.")
        }
        val payload = buildJsonObject {
            put("ok", true); put("child_session_id", outcome.childSessionId.value)
            put("local_id", outcome.localId); put("preset", preset.name)
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private suspend fun checkSpawnLimits(parentSessionId: SessionId): ToolCallResult? {
        val maxDepth = (maxDepthOverride ?: host.maxSubagentDepth).coerceIn(0, AgentProfilePolicy.MAX_SPAWN_DEPTH_HARD_CAP)
        val nextDepth = parentSessionId.value.count { it == ':' } + 1
        if (nextDepth > maxDepth) {
            return failure("MAX_SUBAGENT_DEPTH_EXCEEDED", "Subagent depth $nextDepth exceeds configured maxDepth=$maxDepth.")
        }
        val maxConcurrent = (maxConcurrentOverride ?: host.maxConcurrentSubagents).coerceAtLeast(1)
        val activeCount = try {
            host.listSubagents(parentSessionId).count { it.active }
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            return failure("SUBAGENT_LIST_FAILED", err.message ?: "Failed to check active subagent count.")
        }
        return if (activeCount >= maxConcurrent) {
            failure("MAX_CONCURRENT_SUBAGENTS_EXCEEDED", "Active subagents ($activeCount) reached maxConcurrentSubagents=$maxConcurrent.")
        } else null
    }

    private suspend fun handleAwait(parentSessionId: SessionId, args: JsonObject): ToolCallResult {
        val childId = args.str("child_session_id")
            ?: return failure("MISSING_CHILD_SESSION_ID", "'child_session_id' is required.")
        val result = host.awaitSubagent(parentSessionId, SessionId(childId))
            ?: return failure("SUBAGENT_NOT_FOUND", "No subagent found with id '$childId'.")
        val payload = buildJsonObject {
            put("ok", true); put("child_session_id", result.childSessionId.value)
            put("local_id", result.localId); put("status", result.status.name); put("output", result.output)
            result.errorMessage?.let { put("error", it) }
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private suspend fun handleSteer(parentSessionId: SessionId, args: JsonObject): ToolCallResult {
        val childId = args.str("child_session_id")
            ?: return failure("MISSING_CHILD_SESSION_ID", "'child_session_id' is required.")
        val message = args.str("message") ?: return failure("MISSING_MESSAGE", "'message' is required.")
        val result = try {
            host.steerSubagent(parentSessionId, SessionId(childId), message)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            return failure("SUBAGENT_STEER_FAILED", err.message ?: "Steer failed.")
        }
        val payload = buildJsonObject {
            put("ok", true); put("child_session_id", childId); put("result", result.name)
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private suspend fun handleClose(parentSessionId: SessionId, args: JsonObject): ToolCallResult {
        val childId = args.str("child_session_id")
            ?: return failure("MISSING_CHILD_SESSION_ID", "'child_session_id' is required.")
        val reason = args.str("reason") ?: "Closed by parent"
        val closed = try {
            host.closeSubagent(parentSessionId, SessionId(childId), reason)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            return failure("SUBAGENT_CLOSE_FAILED", err.message ?: "Close failed.")
        }
        return if (closed) {
            ToolCallResult(true, buildJsonObject { put("ok", true); put("child_session_id", childId); put("closed", true) }.toString())
        } else {
            failure("SUBAGENT_NOT_FOUND", "No active or closable subagent found with id '$childId'.")
        }
    }

    private suspend fun handleList(parentSessionId: SessionId): ToolCallResult {
        val items = try {
            host.listSubagents(parentSessionId)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Throwable) {
            return failure("SUBAGENT_LIST_FAILED", err.message ?: "List failed.")
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("subagents", buildJsonArray {
                items.forEach { info ->
                    add(buildJsonObject {
                        put("child_session_id", info.childSessionId.value); put("local_id", info.localId)
                        info.label?.let { put("label", it) }; put("active", info.active)
                        info.status?.let { put("status", it.name) }; put("persistent", info.persistent)
                    })
                }
            })
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private fun failure(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
    )

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val DEFAULT_PROVIDER_ID: String = "subagent"
        const val TOOL_SPAWN: String = "spawn_subagent"
        const val TOOL_AWAIT: String = "await_subagent"
        const val TOOL_STEER: String = "steer_subagent"
        const val TOOL_CLOSE: String = "close_subagent"
        const val TOOL_LIST: String = "list_subagents"

        private val DESCRIPTORS: List<ToolDescriptor> = listOf(
            ToolDescriptor(
                name = TOOL_SPAWN,
                description = "Spawn an isolated durable child subagent to execute a delegated prompt asynchronously.",
                inputSchemaJson = """{"type":"object","properties":{"prompt":{"type":"string"},"label":{"type":"string"},"preset":{"type":"string","enum":["explorer","worker","verifier"]}},"required":["prompt"],"additionalProperties":false}""",
                effectKind = "MUTATING",
            ),
            ToolDescriptor(
                name = TOOL_AWAIT,
                description = "Wait for a spawned child subagent to settle and return its final output and status.",
                inputSchemaJson = """{"type":"object","properties":{"child_session_id":{"type":"string"}},"required":["child_session_id"],"additionalProperties":false}""",
                effectKind = "READ_ONLY",
            ),
            ToolDescriptor(
                name = TOOL_STEER,
                description = "Deliver a live steering message to an active child subagent.",
                inputSchemaJson = """{"type":"object","properties":{"child_session_id":{"type":"string"},"message":{"type":"string"}},"required":["child_session_id","message"],"additionalProperties":false}""",
                effectKind = "MUTATING",
            ),
            ToolDescriptor(
                name = TOOL_CLOSE,
                description = "Interrupt and close a child subagent session.",
                inputSchemaJson = """{"type":"object","properties":{"child_session_id":{"type":"string"},"reason":{"type":"string"}},"required":["child_session_id"],"additionalProperties":false}""",
                effectKind = "MUTATING",
            ),
            ToolDescriptor(
                name = TOOL_LIST,
                description = "List child subagent sessions owned by the current session.",
                inputSchemaJson = """{"type":"object","properties":{},"additionalProperties":false}""",
                effectKind = "READ_ONLY",
            ),
        )
    }
}
