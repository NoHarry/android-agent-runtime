@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun TranscriptState.fact(event: SessionEvent, p: SessionEventPayload.Fact): TranscriptState {
    val turn = event.turnId ?: previous?.turnId ?: p.about?.turn ?: (p.body.json() as? JsonObject)?.text("turn")
    return copy(
        facts = (facts + event).takeLast(300),
        factSeqs = factSeqs + (turn.orEmpty() to (factSeqs[turn.orEmpty()].orEmpty() + event.seq).distinct()),
    )
}

/** Plugin fact views join this pure conversion; they return deterministic parts of the fact's seq. */
internal fun renderTranscriptFact(event: SessionEvent, fact: SessionEventPayload.Fact): List<ConversationItem> {
    if (fact.ns != "app" || fact.kind != "note") return emptyList()
    val body = fact.body.json() as? JsonObject ?: return emptyList()
    val text = body.text("text") ?: return emptyList()
    return listOf(
        ConversationItem.MessageItem(
            transcriptId(event.seq),
            TranscriptRole.NOTICE,
            text,
            turnId = fact.about?.turn ?: body.text("turn") ?: event.turnId,
            at = event.recordedAtEpochMillis,
        ),
    )
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun SessionJson.json(): JsonElement = when (this) {
    SessionJson.Null -> JsonNull
    is SessionJson.Bool -> JsonPrimitive(value)
    is SessionJson.Number -> Json.parseToJsonElement(literal)
    is SessionJson.Text -> JsonPrimitive(value)
    is SessionJson.Array -> JsonArray(values.map { it.json() })
    is SessionJson.Object -> JsonObject(values.mapValues { it.value.json() })
}
