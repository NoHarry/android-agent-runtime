package cc.noharry.agent.appserver.usage
import cc.noharry.agent.appserver.model.UsageFields
import cc.noharry.agent.appserver.model.knownUsageFields
import cc.noharry.agent.appserver.protocol.TokenUsageState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

@cc.noharry.agent.appserver.AppServerPluginApi
data class TokenDelta(
    val inputTokens: Int,
    val outputTokens: Int,
    val totalTokens: Int,
    val cachedInputTokens: Int,
    val cacheHitTokens: Int,
    val cacheMissTokens: Int,
    val reasoningTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
)

internal fun cc.noharry.agent.Usage.toUsageDelta(): TokenDelta {
    // One event is one model request: the runtime sums the call's usage frames and normalizes the Messages API's
    // exclusive cache counts into inclusive inputTokens, so input already covers the cache reads.
    val cacheRead = cacheReadTokens.nonNegativeLong()
    val cacheWrite = cacheWriteTokens.nonNegativeLong().coerceAtMost(MAX_TOKEN_COUNT - cacheRead)
    val input = maxOf(inputTokens.nonNegativeLong(), cacheRead + cacheWrite).saturateToInt()
    val output = outputTokens.nonNegativeLong().saturateToInt()
    val reasoning = reasoningTokens.nonNegativeLong().saturateToInt()
    val miss = (input.toLong() - cacheRead).coerceAtLeast(0L).saturateToInt()
    val total = saturatingSum(input.toLong(), output.toLong(), reasoning.toLong())
    return TokenDelta(
        inputTokens = input,
        outputTokens = output,
        totalTokens = total,
        cachedInputTokens = cacheRead.toInt(),
        cacheHitTokens = cacheRead.toInt(),
        cacheMissTokens = miss,
        reasoningTokens = reasoning,
        cacheWriteTokens = cacheWrite.toInt(),
    )
}

/**
 * The last usage a model call's answer ([text]: its body or its stream's events) reports, reading cached input from the
 * wire protocols' fields and from those of [fields] (a service's own, [cc.noharry.agent.appserver.model.UsageFields]).
 */
internal fun parseTokenUsage(text: String, fields: List<UsageFields> = knownUsageFields()): TokenDelta? =
    usageObjects(text).mapNotNull { usageDelta(it, fields) }.lastOrNull()

private fun usageObjects(text: String): List<JsonObject> {
    val roots = mutableListOf<JsonObject>()
    parseRoot(text)?.let { roots += it }
    text.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith(SSE_DATA_PREFIX) }
        .map { it.removePrefix(SSE_DATA_PREFIX).trim() }
        .filter { it.isNotBlank() && it != SSE_DONE }
        .mapNotNull(::parseRoot)
        .forEach { roots += it }
    return roots.flatMap { root ->
        listOfNotNull(
            root.objectValue("usage"),
            root.objectValue("response")?.objectValue("usage"),
            // The Messages API's message_start nests usage under message.
            root.objectValue("message")?.objectValue("usage"),
        )
    }
}

private fun usageDelta(usage: JsonObject, fields: List<UsageFields>): TokenDelta? {
    val details = usage.objectValue("prompt_tokens_details") ?: usage.objectValue("input_tokens_details")
    val serviceHit = fields.firstNotNullOfOrNull { usage.clampedLongValue(it.cacheHit) }
    val messagesHit = usage.clampedLongValue("cache_read_input_tokens")
    val cached = serviceHit ?: messagesHit ?: details?.clampedLongValue("cached_tokens") ?: 0L
    val serviceMiss = fields.firstNotNullOfOrNull { field -> field.cacheMiss?.let(usage::clampedLongValue) }
    val messagesWrite = usage.clampedLongValue("cache_creation_input_tokens")
    // The Messages API counts cache reads and writes apart from input_tokens.
    val messagesExclusiveCache = messagesHit != null || messagesWrite != null
    // A service's cache miss is uncached input; the Messages API's creation is cache write only.
    val cacheWrite = (serviceMiss ?: messagesWrite ?: 0L).coerceAtMost(MAX_TOKEN_COUNT - cached)
    val rawInput = usage.clampedLongValue("prompt_tokens") ?: usage.clampedLongValue("input_tokens") ?: 0L
    val input = if (messagesExclusiveCache) {
        (rawInput + cached + cacheWrite).saturateToInt()
    } else {
        val effectiveMiss = serviceMiss ?: (rawInput - cached).coerceAtLeast(0L)
        maxOf(rawInput, (cached + effectiveMiss).coerceAtMost(MAX_TOKEN_COUNT)).saturateToInt()
    }
    val miss = (serviceMiss?.coerceAtMost(MAX_TOKEN_COUNT - cached) ?: (input.toLong() - cached).coerceAtLeast(0L)).saturateToInt()
    val output = (usage.clampedLongValue("completion_tokens") ?: usage.clampedLongValue("output_tokens") ?: 0L).saturateToInt()
    val reasoning = (usage.objectValue("completion_tokens_details")?.clampedLongValue("reasoning_tokens")
        ?: usage.objectValue("output_tokens_details")?.clampedLongValue("reasoning_tokens")
        ?: 0L).saturateToInt()
    val total = usage.clampedLongValue("total_tokens")?.saturateToInt()
        ?: saturatingSum(input.toLong(), output.toLong(), reasoning.toLong())
    if (input == 0 && output == 0 && total == 0 && cached == 0L && cacheWrite == 0L) return null
    return TokenDelta(
        inputTokens = input,
        outputTokens = output,
        totalTokens = total,
        cachedInputTokens = cached.toInt(),
        cacheHitTokens = cached.toInt(),
        cacheMissTokens = miss,
        reasoningTokens = reasoning,
        cacheWriteTokens = cacheWrite.toInt(),
    )
}

private fun parseRoot(text: String): JsonObject? =
    try {
        JSON.parseToJsonElement(text.trim()).jsonObject
    } catch (_: RuntimeException) {
        null
    }

private fun JsonObject.objectValue(name: String): JsonObject? =
    this[name] as? JsonObject

private fun JsonObject.clampedLongValue(name: String): Long? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.longOrNull?.takeIf { it >= 0L }?.coerceAtMost(MAX_TOKEN_COUNT)
}

private fun Int.nonNegativeLong(): Long = coerceAtLeast(0).toLong()

private fun Long.saturateToInt(): Int = coerceIn(0L, MAX_TOKEN_COUNT).toInt()

private fun saturatingAdd(left: Int, right: Int): Int =
    (left.nonNegativeLong() + right.nonNegativeLong()).saturateToInt()

private fun saturatingSum(a: Long, b: Long, c: Long): Int =
    (a.coerceIn(0L, MAX_TOKEN_COUNT) + b.coerceIn(0L, MAX_TOKEN_COUNT) + c.coerceIn(0L, MAX_TOKEN_COUNT)).saturateToInt()

private val JSON = Json { ignoreUnknownKeys = true }
private const val SSE_DATA_PREFIX = "data:"
private const val SSE_DONE = "[DONE]"
private const val PERCENT = 100
private const val MAX_TOKEN_COUNT = Int.MAX_VALUE.toLong()

/** [this] with one more request's [delta]. */
internal fun TokenUsageState.plus(delta: TokenDelta): TokenUsageState {
    val nextCached = saturatingAdd(cachedInputTokens, delta.cachedInputTokens)
    val nextCacheHit = saturatingAdd(cacheHitTokens, delta.cacheHitTokens)
    return copy(
        requestCount = saturatingAdd(requestCount, 1),
        inputTokens = saturatingAdd(inputTokens, delta.inputTokens),
        outputTokens = saturatingAdd(outputTokens, delta.outputTokens),
        reasoningTokens = saturatingAdd(reasoningTokens, delta.reasoningTokens),
        totalTokens = saturatingAdd(totalTokens, delta.totalTokens),
        cachedInputTokens = nextCached,
        cacheWriteTokens = saturatingAdd(cacheWriteTokens, delta.cacheWriteTokens).coerceAtMost(Int.MAX_VALUE - nextCached),
        cacheHitTokens = nextCacheHit,
        cacheMissTokens = saturatingAdd(cacheMissTokens, delta.cacheMissTokens).coerceAtMost(Int.MAX_VALUE - nextCacheHit),
    )
}
