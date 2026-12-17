package cc.noharry.agent.appserver.sample.notes

import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.client.AppClient

/** A model service the user connects: an endpoint URL, model identifier, and API key. */
class ModelChoice(val baseUrl: String, val model: String, val apiKey: String)

// guide:start use-model
/** Connects the server to [choice] atomically via `config/connect` without restarting active storage. */
suspend fun AppClient.use(choice: ModelChoice) {
    connectModel(
        ConfigConnectParams(
            providerId = "notes-custom",
            baseUrl = choice.baseUrl,
            wire = "chat_completions",
            model = choice.model,
            apiKey = choice.apiKey.ifBlank { null },
            setActive = true,
        ),
    )
}
// guide:end use-model

// guide:start transcript
/** Formats canonical session items as readable conversation lines. */
fun formatTranscript(items: List<SessionItemDto>): String = items.mapNotNull { item ->
    when (item.kind) {
        "user_message", "user_steer" -> item.text?.let { "> $it" }
        "agent_message" -> item.text?.takeIf { it.isNotBlank() }
        "error" -> item.text?.let { "! $it" }
        else -> null
    }
}.joinToString("\n\n")
// guide:end transcript
