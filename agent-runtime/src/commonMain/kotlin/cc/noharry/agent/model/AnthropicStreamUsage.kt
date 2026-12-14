package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Anthropic stream usage frames are partial cumulative snapshots, not additive counters.
 *
 * Compatible endpoints may send a rough prefill estimate in `message_start` and only report
 * finalized token/cache counts in `message_delta`, so snapshots are merged across the stream
 * and emitted once when the stream finishes cleanly.
 */
internal class AnthropicStreamUsage {
    private var snapshot = JsonObject(emptyMap())

    fun record(fields: JsonObject) {
        val updates = fields.filterValues { it !is JsonNull }
        if (updates.isNotEmpty()) snapshot = JsonObject(snapshot + updates)
    }

    fun finish(): ModelEvent.UsageDelta? = snapshot.modelUsageDelta()
}
