@file:OptIn(ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.extensions

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The runtime's extension points, with no network and no key: a custom [ModelClient], a custom [ToolProvider],
 * and a [ToolPolicyEvaluator] that refuses a destructive call whatever the model asks for.
 *
 *     ./gradlew :samples:extensions:run
 */
fun main() = runBlocking { runSample().forEach(::println) }

/** Runs one request and returns what happened, a line per step, ending with the notes kept. */
suspend fun runSample(): List<String> {
    val notes = mutableListOf("call the dentist")
    val transcript = mutableListOf<String>()
    val store = MemorySessionStore()
    val runtime = DefaultAgentRuntime(
        store = store,
        config = RuntimeConfig(
            modelClient = ScriptedModel(),
            toolProviders = listOf(NotesToolProvider(notes)),
            defaultApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
        ),
    )
    val binding = TurnExecutionBinding(
        toolPolicyEvaluator = ToolPolicyEvaluator { toolName, _, _, _, _ ->
            if (toolName == "clear") {
                val reason = "Deleting notes is not allowed here."
                transcript += "refused $toolName: $reason"
                ToolPolicyDecision.Deny(reason = reason, code = "POLICY_DENIED")
            } else {
                ToolPolicyDecision.Allow
            }
        },
    )
    try {
        val session = runtime.createSession()
        session.startTurn(TurnInput.text("Remember to buy milk, then tidy up my notes."), binding = binding)
            .events.collect { event ->
                when (event) {
                    is TurnEvent.ItemStarted -> (event.item as? SessionItem.ToolCall)?.let {
                        transcript += "model called ${it.tool}"
                    }
                    is TurnEvent.TurnCompleted -> transcript += "answer: ${event.result.finalResponse}"
                    is TurnEvent.TurnFailed -> transcript += "failed: ${event.error.code}"
                    else -> Unit
                }
            }
    } finally {
        runtime.shutdown()
        store.close()
    }
    return transcript + "notes: $notes"
}

private class NotesToolProvider(private val notes: MutableList<String>) : ToolProvider {
    override val providerId: String = "notes"
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "save",
            description = "Saves a note.",
            inputSchemaJson = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            effectKind = RuntimeEffectKind.MUTATING.name,
        ),
        ToolDescriptor(
            name = "clear",
            description = "Deletes every note.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = RuntimeEffectKind.MUTATING.name,
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        when (toolName) {
            "save" -> {
                val text = Json.parseToJsonElement(argumentsJson).jsonObject.getValue("text").jsonPrimitive.content
                notes += text
                ToolCallResult(true, "saved")
            }
            "clear" -> {
                notes.clear()
                ToolCallResult(true, "cleared")
            }
            else -> ToolCallResult(false, "unknown tool")
        }
}

/** A deterministic scripted [ModelClient] that saves a note, tries to clear all notes, and summarizes the outcome. */
class ScriptedModel : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val toolMessages = request.messages.filter { it.role == "tool" }
        when (toolMessages.size) {
            0 -> emit(ModelEvent.ToolCall("call-1", "save", """{"text":"buy milk"}"""))
            1 -> emit(ModelEvent.ToolCall("call-2", "clear", "{}"))
            else -> {
                val refused = "POLICY_DENIED" in toolMessages.last().content
                val cleared = if (refused) "clearing the notes was refused" else "the notes are cleared"
                emit(ModelEvent.TextDelta("""Saved "buy milk"; $cleared."""))
            }
        }
        emit(ModelEvent.Completed)
    }
}
