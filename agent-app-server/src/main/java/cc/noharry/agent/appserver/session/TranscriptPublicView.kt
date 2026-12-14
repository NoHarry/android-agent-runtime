@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import kotlinx.serialization.json.*

internal typealias TranscriptFactRenderer = (SessionEvent, SessionEventPayload.Fact) -> List<ConversationItem>

@OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
internal val patternView: (String) -> String = cc.noharry.agent.runtime.AppServerTranscriptAccess::patternView

internal data class TranscriptView(val text: (String) -> String, val credentialsKey: Int)

/** The view is captured before the SDK read, which may suspend across a credential change. */
internal class PublicTranscriptPage(val snapshot: ThreadSnapshot, val view: TranscriptView) {
    fun at(current: TranscriptView): ThreadSnapshot = if (view == current) snapshot else
        snapshot.copy(items = snapshot.items.map { it.publicView(current.text) })
}

/** Only exact rows from a matching public page or this window's previous rendering can skip the view. */
internal class PublicTranscriptRows {
    private var view: TranscriptView? = null
    private var rows = java.util.IdentityHashMap<ConversationItem, ConversationItem>()

    fun of(items: List<ConversationItem>, current: TranscriptView, page: PublicTranscriptPage?): List<ConversationItem> {
        if (view != current) {
            rows.clear()
            view = current
        }
        if (page != null && page.view == current) {
            page.snapshot.items.forEach { row -> if (row.id >= 0) rows[row] = row }
        }
        val next = java.util.IdentityHashMap<ConversationItem, ConversationItem>(items.size)
        val shown = items.map { row -> (rows[row] ?: row.publicView(current.text)).also { next[row] = it } }
        rows = next
        return shown
    }
}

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

internal fun SessionTurn.publicView(text: (String) -> String): SessionTurn = copy(scene = text(scene), userText = text(userText),
    finalResponse = text(finalResponse), replaySummary = text(replaySummary), tools = tools.map { it.publicView(text) })

internal fun SessionToolCall.publicView(text: (String) -> String): SessionToolCall =
    copy(toolName = text(toolName), argumentsPreview = text(argumentsPreview), resultPreview = text(resultPreview))
