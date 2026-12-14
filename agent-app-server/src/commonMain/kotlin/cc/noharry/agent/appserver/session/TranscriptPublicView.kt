@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionToolCall
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal typealias TranscriptFactRenderer = (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem>

internal val patternView: (String) -> String = ::defaultPatternView

internal data class TranscriptView(val text: (String) -> String, val credentialsKey: Int)

/** The view is captured before the SDK read, which may suspend across a credential change. */
internal class PublicTranscriptPage(val snapshot: ThreadSnapshot, val view: TranscriptView) {
    fun at(current: TranscriptView): ThreadSnapshot = if (view == current) snapshot else
        snapshot.copy(items = snapshot.items.map { it.publicView(current.text) })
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
    is ConversationItem.TurnHeader -> {
        val safe = text(fullText)
        val prefix = fullText.takeWhole(TURN_PREVIEW_CHARS)
        val shown = when (preview) {
            prefix -> safe.takeWhole(TURN_PREVIEW_CHARS)
            prefix.replace("\n", " ") -> safe.takeWhole(TURN_PREVIEW_CHARS).replace("\n", " ")
            else -> preview
        }
        copy(label = text(label), preview = text(shown), fullText = safe)
    }
    is ConversationItem.MessageItem -> copy(content = text(content))
    is ConversationItem.ToolCallItem -> copy(toolName = text(toolName), argumentsJson = argumentsJson?.let(text), resultJson = resultJson?.let(text))
    is ConversationItem.ConfirmationItem -> copy(domain = text(domain))
    is ConversationItem.RuntimePhaseItem -> copy(title = text(title), body = text(body))
}

internal fun SessionSummary.publicView(text: (String) -> String): SessionSummary =
    copy(title = text(title), compactedSummary = text(compactedSummary))

internal fun SessionTurn.publicView(text: (String) -> String): SessionTurn = copy(
    scene = text(scene),
    userText = text(userText),
    finalResponse = text(finalResponse),
    replaySummary = text(replaySummary),
    tools = tools.map { it.publicView(text) },
)

internal fun SessionToolCall.publicView(text: (String) -> String): SessionToolCall =
    copy(toolName = text(toolName), argumentsPreview = text(argumentsPreview), resultPreview = text(resultPreview))
