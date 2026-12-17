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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Pure-KMP Ring-2 [ToolProvider] exposing `spawn_subagent` and `await_subagent` over Ring-1 [SubagentHost].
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
) : ToolProvider {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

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
            else -> failure("UNKNOWN_TOOL", "Unknown subagent tool '$toolName'.")
        }
    }

    private suspend fun handleSpawn(
        parentSessionId: SessionId,
        args: JsonObject,
        context: ToolCallContext,
    ): ToolCallResult {
        val prompt = args.str("prompt") ?: return failure("MISSING_PROMPT", "'prompt' is required.")
        val label = args.str("label")
        val callId = context.operationId.takeIf(String::isNotBlank) ?: context.requestId.ifBlank { "subagent-call" }
        val parentTurnId = context.turnId ?: context.requestId.takeIf(String::isNotBlank)?.let(::TurnId)
        val outcome = host.spawnSubagent(
            parentSessionId = parentSessionId,
            callId = callId,
            prompt = prompt,
            label = label,
            parentTurnId = parentTurnId,
            bindingFactory = childBindingFactory,
        )
        val payload = buildJsonObject {
            put("ok", true)
            put("child_session_id", outcome.childSessionId.value)
            put("local_id", outcome.localId)
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private suspend fun handleAwait(parentSessionId: SessionId, args: JsonObject): ToolCallResult {
        val childId = args.str("child_session_id")
            ?: return failure("MISSING_CHILD_SESSION_ID", "'child_session_id' is required.")
        val result = host.awaitSubagent(parentSessionId, SessionId(childId))
            ?: return failure("SUBAGENT_NOT_FOUND", "No subagent found with id '$childId'.")
        val payload = buildJsonObject {
            put("ok", true)
            put("child_session_id", result.childSessionId.value)
            put("local_id", result.localId)
            put("status", result.status.name)
            put("output", result.output)
            result.errorMessage?.let { put("error", it) }
        }.toString()
        return ToolCallResult(success = true, resultJson = payload)
    }

    private fun failure(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
    )

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val DEFAULT_PROVIDER_ID: String = "subagent"
        const val TOOL_SPAWN: String = "spawn_subagent"
        const val TOOL_AWAIT: String = "await_subagent"

        private val DESCRIPTORS: List<ToolDescriptor> = listOf(
            ToolDescriptor(
                name = TOOL_SPAWN,
                description = "Spawn an isolated durable child subagent to execute a delegated prompt asynchronously.",
                inputSchemaJson = """{"type":"object","properties":{"prompt":{"type":"string","description":"Task instructions for the child subagent."},"label":{"type":"string","description":"Optional short label for the child subagent."}},"required":["prompt"],"additionalProperties":false}""",
                effectKind = "MUTATING",
            ),
            ToolDescriptor(
                name = TOOL_AWAIT,
                description = "Wait for a spawned child subagent to settle and return its final output and status.",
                inputSchemaJson = """{"type":"object","properties":{"child_session_id":{"type":"string","description":"The child_session_id returned by spawn_subagent."}},"required":["child_session_id"],"additionalProperties":false}""",
                effectKind = "READ_ONLY",
            ),
        )
    }
}
