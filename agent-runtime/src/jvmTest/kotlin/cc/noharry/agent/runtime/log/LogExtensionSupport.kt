@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson

// What the extension API's tests read of a record as a host gets it (a SessionEvent): its type, its payload and envelope.

/** The record's type in the catalogue (`fact`, `run.started`, ...). */
internal val SessionEvent.recordType: String? get() = (payload as? SessionEventPayload.Unknown)?.type ?: type.wireName.takeIf { it.isNotEmpty() }

/** String fields the example fact and usage projections read through the formal v3 payloads. */
internal fun SessionEvent.text(key: String): String? = when (val p = payload) {
    is SessionEventPayload.Fact -> when (key) { "ns" -> p.ns; "kind" -> p.kind; "key" -> p.key; else -> null }
    is SessionEventPayload.UsageRecorded -> when (key) { "purpose" -> p.purpose; "model" -> p.model; else -> null }
    else -> null
}

/** JSON values used by the examples' text snapshots, retaining their original catalogue shape. */
internal fun SessionEvent.obj(key: String): SessionJson.Object? = when (val p = payload) {
    is SessionEventPayload.Fact -> when (key) {
        "body" -> p.body as? SessionJson.Object
        "about" -> p.about?.let { about -> stringObject("thread" to about.thread, "callId" to about.callId, "turn" to about.turn, "span" to about.span) }
        else -> null
    }
    is SessionEventPayload.UsageRecorded -> if (key == "usage") SessionJson.Object(linkedMapOf(
        "in" to SessionJson.Number(p.usage.input.toString()), "out" to SessionJson.Number(p.usage.output.toString()),
        "reasoning" to SessionJson.Number(p.usage.reasoning.toString()), "cacheRead" to SessionJson.Number(p.usage.cacheRead.toString()),
        "cacheWrite" to SessionJson.Number(p.usage.cacheWrite.toString()),
    )) else null
    else -> null
}

private fun stringObject(vararg entries: Pair<String, String?>): SessionJson.Object =
    SessionJson.Object(entries.mapNotNull { (key, value) -> value?.let { key to SessionJson.Text(it) } }.toMap())

/** [value] as compact JSON text, numbers as written. */
internal fun render(value: SessionJson?): String = when (value) {
    null -> "-"
    SessionJson.Null -> "null"
    is SessionJson.Bool -> value.value.toString()
    is SessionJson.Number -> value.literal
    is SessionJson.Text -> "\"${value.value}\""
    is SessionJson.Array -> value.values.joinToString(",", "[", "]") { render(it) }
    is SessionJson.Object -> value.values.entries.joinToString(",", "{", "}") { (key, child) -> "\"$key\":${render(child)}" }
}

/**
 * A host's projection of the facts of its log: one line per fact (`ns/kind/key/body@seq span cause about`), as a list
 * that each fact replaces with a longer one; its snapshot is the lines.
 */
internal open class FactLines(override val id: String = "fact-lines", override val version: Int = 1) : LogProjection<List<String>> {
    override fun initial(): List<String> = emptyList()

    override fun apply(state: List<String>, event: SessionEvent): List<String> {
        if (event.recordType != "fact") return state
        val line = "${event.text("ns")}/${event.text("kind")}/${event.text("key")}/${render(event.obj("body"))}" +
            "@${event.seq} ${(event.spanId ?: "-")} ${event.causes} ${render(event.obj("about"))}"
        return state + line
    }

    override fun encode(state: List<String>): String? = state.joinToString("\n")

    override fun decode(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split('\n')
}

/** Counts the records of each type a log holds, without snapshots: folded from the first record at each load. */
internal object RecordCounts : LogProjection<Map<String, Int>> {
    override val id = "record-counts"
    override val version = 1

    override fun initial(): Map<String, Int> = emptyMap()

    override fun apply(state: Map<String, Int>, event: SessionEvent): Map<String, Int> {
        val type = event.recordType ?: return state
        return state + (type to (state[type] ?: 0) + 1)
    }
}

/** The usage records a log holds (`usage.recorded`), with their turn when they name one; snapshots as lines. */
internal object UsageLines : LogProjection<List<String>> {
    override val id = "usage-lines"
    override val version = 1

    override fun initial(): List<String> = emptyList()

    override fun apply(state: List<String>, event: SessionEvent): List<String> =
        if (event.recordType != "usage.recorded") state
        else state + "${event.text("purpose")}/${event.text("model")} ${render(event.obj("usage"))} ${(event.turnId ?: "-")}"

    override fun encode(state: List<String>): String? = state.joinToString("\n")

    override fun decode(text: String): List<String> = if (text.isEmpty()) emptyList() else text.split('\n')
}
