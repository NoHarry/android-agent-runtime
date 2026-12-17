package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Anthropic stream usage frames are partial cumulative snapshots, not additive counters.
 *
 * Compatible endpoints may send a rough prefill estimate in `message_start` and only report
 * finalized token/cache counts in `message_delta`, so valid counter snapshots are merged across
 * the stream (including nested token-detail objects field-by-field) and emitted once on clean
 * logical termination.
 */
internal class AnthropicStreamUsage {
    private var snapshot = JsonObject(emptyMap())

    fun record(fields: JsonObject) {
        val merged = snapshot.toMutableMap()
        var changed = false
        for ((key, value) in fields) {
            when {
                key in TOP_LEVEL_COUNTERS -> {
                    if (value.nonNegativeLongOrNull() != null) {
                        merged[key] = value
                        changed = true
                    }
                }
                key in DETAIL_COUNTERS -> {
                    val incoming = value as? JsonObject ?: continue
                    val updated = mergeDetailObject(
                        existing = merged[key] as? JsonObject,
                        incoming = incoming,
                        allowedKeys = DETAIL_COUNTERS.getValue(key),
                    )
                    if (updated != null) {
                        merged[key] = updated
                        changed = true
                    }
                }
            }
        }
        if (changed) snapshot = JsonObject(merged)
    }

    fun finish(): ModelEvent.UsageDelta? = snapshot.modelUsageDelta()

    private fun mergeDetailObject(
        existing: JsonObject?,
        incoming: JsonObject,
        allowedKeys: Set<String>,
    ): JsonObject? {
        val merged = existing?.toMutableMap() ?: linkedMapOf<String, JsonElement>()
        var changed = false
        for ((key, value) in incoming) {
            if (key in allowedKeys && value.nonNegativeLongOrNull() != null) {
                merged[key] = value
                changed = true
            }
        }
        return if (changed) JsonObject(merged) else null
    }

    private companion object {
        val TOP_LEVEL_COUNTERS = setOf(
            "prompt_tokens",
            "input_tokens",
            "completion_tokens",
            "output_tokens",
            "prompt_cache_hit_tokens",
            "cache_read_input_tokens",
            "prompt_cache_miss_tokens",
            "cache_creation_input_tokens",
        )
        val DETAIL_COUNTERS = mapOf(
            "prompt_tokens_details" to setOf("cached_tokens", "cache_write_tokens"),
            "input_tokens_details" to setOf("cached_tokens", "cache_write_tokens"),
            "completion_tokens_details" to setOf("reasoning_tokens"),
            "output_tokens_details" to setOf("reasoning_tokens"),
        )
    }
}
