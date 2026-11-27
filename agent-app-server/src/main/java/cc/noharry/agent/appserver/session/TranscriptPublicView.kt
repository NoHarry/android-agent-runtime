@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import kotlinx.serialization.json.*

internal typealias TranscriptFactRenderer = (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem>

/** One page holds an immutable plugin renderer snapshot; the reducer never calls a plugin. */
internal fun transcriptFactViewSnapshot(): TranscriptFactRenderer {
    val plugins = cc.noharry.agent.appserver.server.PluginFactRenderers.snapshot()
    return { event, fact ->
        renderTranscriptFact(event, fact).ifEmpty {
            val row = plugins(event, fact)
            if (row == null) emptyList() else listOf(if (row.title == null) {
                ConversationItem.MessageItem(transcriptId(event.seq), row.role, row.text,
                    turnId = fact.about?.turn ?: event.turnId, at = event.recordedAtEpochMillis)
            } else ConversationItem.RuntimePhaseItem(transcriptId(event.seq), row.title, row.text,
                turnId = fact.about?.turn ?: event.turnId, at = event.recordedAtEpochMillis))
        }
    }
}

/** Renderers see a credential view of structured fields before they can detach a value from its field name. */
internal fun SessionJson.publicView(text: (String) -> String): SessionJson = runCatching {
    Json.parseToJsonElement(text(json().toString())).sessionJson()
}.getOrDefault(SessionJson.Null)

private fun JsonElement.sessionJson(): SessionJson = when (this) {
    JsonNull -> SessionJson.Null
    is JsonObject -> SessionJson.Object(mapValues { it.value.sessionJson() })
    is JsonArray -> SessionJson.Array(map { it.sessionJson() })
    is JsonPrimitive -> when {
        isString -> SessionJson.Text(content)
        booleanOrNull != null -> SessionJson.Bool(booleanOrNull!!)
        else -> SessionJson.Number(content)
    }
}

/** The public transcript/board view only; P11 and prompt inputs retain the logged content. */
internal fun ConversationItem.publicView(text: (String) -> String): ConversationItem = when (this) {
    is ConversationItem.TurnHeader -> copy(label = text(label), preview = text(preview), fullText = text(fullText))
    is ConversationItem.MessageItem -> copy(content = text(content))
    is ConversationItem.ToolCallItem -> copy(toolName = text(toolName), argumentsJson = argumentsJson?.let(text), resultJson = resultJson?.let(text))
    is ConversationItem.ConfirmationItem -> copy(domain = text(domain))
    is ConversationItem.RuntimePhaseItem -> copy(title = text(title), body = text(body))
}

internal fun SessionSummary.publicView(text: (String) -> String): SessionSummary =
    copy(title = text(title), compactedSummary = text(compactedSummary))

internal fun SessionTurn.publicView(text: (String) -> String): SessionTurn = copy(scene = text(scene), userText = text(userText),
    finalResponse = text(finalResponse), replaySummary = text(replaySummary), tools = tools.map { it.publicView(text) })

internal fun SessionToolCall.publicView(text: (String) -> String): SessionToolCall =
    copy(toolName = text(toolName), argumentsPreview = text(argumentsPreview), resultPreview = text(resultPreview))
