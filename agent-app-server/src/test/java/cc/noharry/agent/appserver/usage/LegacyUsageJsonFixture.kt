package cc.noharry.agent.appserver.usage

import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.UsageDays
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The pre-log ledger codec, retained only as the compatibility tests' baseline. */
internal fun usageJson(days: UsageDays, ranAt: Map<String, String> = emptyMap()): String = buildJsonObject {
    put("version", 1)
    if (ranAt.isNotEmpty()) putJsonObject("ranAt") { ranAt.forEach { (model, baseUrl) -> put(model, baseUrl) } }
    putJsonObject("days") {
        days.forEach { (day, models) ->
            putJsonObject(day) {
                models.forEach { (model, usage) ->
                    putJsonObject(model) {
                        put("requests", usage.requests)
                        put("input", usage.inputTokens)
                        put("cacheRead", usage.cacheReadTokens)
                        put("cacheWrite", usage.cacheWriteTokens)
                        put("output", usage.outputTokens)
                    }
                }
            }
        }
    }
}.toString()

internal fun parseUsage(text: String): UsageDays {
    val days = Json.parseToJsonElement(text).jsonObject["days"]?.jsonObject ?: return emptyMap()
    return days.mapValues { (_, models) ->
        models.jsonObject.mapValues { (_, value) ->
            val usage = value.jsonObject
            fun long(name: String) = usage[name]?.jsonPrimitive?.longOrNull ?: 0L
            ModelUsage(long("requests"), long("input"), long("cacheRead"), long("cacheWrite"), long("output"))
        }
    }
}
