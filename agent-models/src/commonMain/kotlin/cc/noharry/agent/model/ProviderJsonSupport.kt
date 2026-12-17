package cc.noharry.agent.model

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import okio.Buffer
import okio.IOException
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelResponseMetadata

internal fun providerRequest(
    url: String,
    headers: Map<String, String>,
    body: JsonObject,
): HttpRequest = HttpRequest(
    method = "POST",
    url = url,
    headers = headers + ("Content-Type" to "application/json"),
    body = body.toString().encodeToByteArray(),
)

/**
 * The messages a wire without mid-conversation tool changes can take: a system update that only loads deferred tools
 * is dropped (those tools go out as ordinary tools there).
 */
@OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
internal fun List<ModelMessage>.withoutToolLoads(): List<ModelMessage> =
    filterNot { it.role == "system" && it.content.isBlank() && it.toolAdditions.isNotEmpty() }

internal fun JsonObjectBuilder.putMessages(request: ModelRequest) {
    putJsonArray("messages") {
        for (message in request.messages.withoutToolLoads()) {
            add(kotlinx.serialization.json.buildJsonObject {
                put("role", message.role)
                put("content", message.content)
            })
        }
    }
}

internal fun ModelMessage.isAssistantToolCall(): Boolean =
    role == "assistant" && !toolCallId.isNullOrBlank() && !toolName.isNullOrBlank()

internal fun ModelMessage.isToolResult(): Boolean =
    role == "tool" && !toolCallId.isNullOrBlank()

/**
 * OpenAI-style tool outputs carry text only, so a tool result's images follow it in one user
 * message naming the call. Anthropic carries them inside `tool_result` instead.
 */
internal fun ModelMessage.toolResultImagesFollowUp(): ModelMessage? =
    if (!isToolResult() || images.isEmpty()) {
        null
    } else {
        ModelMessage(role = "user", content = "$TOOL_RESULT_IMAGES_LABEL $toolCallId:", images = images)
    }

internal const val TOOL_RESULT_IMAGES_LABEL = "Attached image(s) from tool result"

@OptIn(ExperimentalEncodingApi::class)
internal fun ModelImage.base64Data(): String =
    Base64.encode(bytes)

internal fun ModelImage.dataUrl(): String =
    "data:$mediaType;base64,${base64Data()}"

internal fun endpoint(baseUrl: String, path: String): String =
    baseUrl.trimEnd('/').let { base ->
        if (base.endsWith(path)) base else base + path
    }

internal suspend fun executeProviderRequest(
    provider: String,
    transport: HttpTransport,
    request: HttpRequest,
): HttpResponse =
    try {
        transport.execute(request)
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    }

internal suspend fun streamProviderRequest(
    provider: String,
    transport: HttpTransport,
    request: HttpRequest,
): Flow<HttpEvent> =
    try {
        transport.stream(request)
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    }

internal fun requireProviderSuccess(provider: String, response: HttpResponse) {
    if (response.statusCode !in 200..299) {
        throw providerHttpFailure(provider, response.statusCode, response.body)
    }
}

/** Shared strict decoding for adapters that must withhold executable calls until the response is valid. */
@InternalAgentRuntimeApi
fun parseStrictProviderObject(raw: String): JsonObject? {
    if (!isStrictProviderJson(raw)) return null
    return try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun parseObject(text: String): JsonObject {
    // An object-valued tool input loses duplicate keys as soon as it becomes a JsonObject.
    require(!hasDuplicateJsonKeys(text)) { "Duplicate JSON object key in provider response." }
    return Json.parseToJsonElement(text) as JsonObject
}

internal fun parseProviderObject(provider: String, text: String): JsonObject =
    try {
        parseObject(text)
    } catch (error: RuntimeException) {
        throw providerMalformedResponse(provider, error)
    }

internal fun parseObjectOrEmpty(text: String): JsonObject =
    try {
        Json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
    } catch (_: SerializationException) {
        JsonObject(emptyMap())
    } catch (_: IllegalArgumentException) {
        JsonObject(emptyMap())
    }

internal suspend fun streamText(events: Flow<HttpEvent>): String {
    val output = Buffer()
    events.collect { event ->
        when (event) {
            is HttpEvent.Response -> Unit
            is HttpEvent.Data -> output.write(event.bytes)
            HttpEvent.Done -> Unit
        }
    }
    return output.readUtf8()
}

internal suspend fun providerStreamText(provider: String, events: Flow<HttpEvent>): String =
    try {
        var failureStatus: Int? = null
        val output = Buffer()
        events.collect { event ->
            when (event) {
                is HttpEvent.Response -> {
                    if (event.statusCode !in 200..299) failureStatus = event.statusCode
                }
                is HttpEvent.Data -> if (failureStatus == null) {
                    output.write(event.bytes)
                } else {
                    output.writeCapped(event.bytes)
                }
                HttpEvent.Done -> Unit
            }
        }
        failureStatus?.let { throw providerHttpFailure(provider, it, output.readByteArray()) }
        output.readUtf8()
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        currentCoroutineContext().ensureActive()
        if (error is ModelClientException) throw error
        throw providerTransportFailure(provider, error)
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    }

internal data class ProviderSseEvent(val name: String?, val data: String)

internal fun providerSsePayloads(provider: String, events: Flow<HttpEvent>): Flow<String> =
    providerSseEvents(provider, events).map { it.data }

internal fun providerSseEvents(
    provider: String,
    events: Flow<HttpEvent>,
    includeEmptyNamedEvents: Boolean = false,
): Flow<ProviderSseEvent> = flow {
    val parser = ProviderSseParser(includeEmptyNamedEvents)
    val failureBody = Buffer()
    var failureStatus: Int? = null
    try {
        events.collect { event ->
            when (event) {
                is HttpEvent.Response -> if (event.statusCode !in 200..299) failureStatus = event.statusCode
                is HttpEvent.Data -> if (failureStatus == null) {
                    parser.feed(event.bytes) { emit(it) }
                } else {
                    failureBody.writeCapped(event.bytes)
                }
                HttpEvent.Done -> Unit
            }
        }
        failureStatus?.let { throw providerHttpFailure(provider, it, failureBody.readByteArray()) }
        parser.finish { emit(it) }
    } catch (error: CancellationException) {
        throw error
    } catch (error: RuntimeException) {
        currentCoroutineContext().ensureActive()
        if (error is ModelClientException) throw error
        throw providerTransportFailure(provider, error)
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw providerTransportFailure(provider, error)
    }
}

private class ProviderSseParser(
    private val includeEmptyNamedEvents: Boolean,
) {
    private val current = mutableListOf<String>()
    private var eventName: String? = null
    private val pending = Buffer()

    suspend fun feed(bytes: ByteArray, emitEvent: suspend (ProviderSseEvent) -> Unit) {
        for (byte in bytes) {
            if (byte == NEWLINE_BYTE) {
                processLine(pending.readUtf8(), emitEvent)
            } else {
                pending.writeByte(byte.toInt())
            }
        }
    }

    suspend fun finish(emitEvent: suspend (ProviderSseEvent) -> Unit) {
        if (pending.size > 0L) processLine(pending.readUtf8(), emitEvent)
        flush(emitEvent)
    }

    private suspend fun processLine(rawLine: String, emitEvent: suspend (ProviderSseEvent) -> Unit) {
        val line = rawLine.removeSuffix("\r")
        when {
            line.isBlank() -> flush(emitEvent)
            line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
            line.startsWith("data:") -> current += line.removePrefix("data:").trimStart()
        }
    }

    private suspend fun flush(emitEvent: suspend (ProviderSseEvent) -> Unit) {
        val payload = current.joinToString("\n").trim()
        val named = eventName?.takeIf { it.isNotBlank() }
        when {
            payload == "[DONE]" -> {
                if (includeEmptyNamedEvents && named != null) emitEvent(ProviderSseEvent(named, ""))
            }
            payload.isNotBlank() -> emitEvent(ProviderSseEvent(named, payload))
            includeEmptyNamedEvents && named != null -> emitEvent(ProviderSseEvent(named, ""))
        }
        eventName = null
        current.clear()
    }
}

private fun Buffer.writeCapped(bytes: ByteArray) {
    val remaining = MAX_PROVIDER_ERROR_BODY_BYTES - size.toInt()
    if (remaining > 0) write(bytes, 0, minOf(remaining, bytes.size))
}

internal data class ParsedUrlAuthority(val host: String, val port: Int?)

internal fun parseUrlAuthority(rawUrl: String): ParsedUrlAuthority? {
    val trimmed = rawUrl.trim()
    val schemeSep = trimmed.indexOf("://")
    if (schemeSep <= 0) return null
    val afterScheme = trimmed.substring(schemeSep + 3)
    val endIdx = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, endIdx).substringAfterLast('@')
    if (authority.isEmpty()) return null
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close <= 1) return null
        val host = authority.substring(0, close + 1)
        val rest = authority.substring(close + 1)
        if (rest.isEmpty()) return ParsedUrlAuthority(host, null)
        if (!rest.startsWith(":")) return null
        val port = rest.substring(1).toIntOrNull()?.takeIf { it > 0 } ?: return null
        return ParsedUrlAuthority(host, port)
    }
    val colon = authority.lastIndexOf(':')
    if (colon < 0) return ParsedUrlAuthority(authority, null)
    val host = authority.substring(0, colon)
    if (host.isEmpty() || ':' in host) return null
    val port = authority.substring(colon + 1).toIntOrNull()?.takeIf { it > 0 } ?: return null
    return ParsedUrlAuthority(host, port)
}

internal fun ssePayloads(text: String): List<String> {
    val frames = mutableListOf<String>()
    val current = mutableListOf<String>()
    fun flush() {
        val payload = current.joinToString("\n").trim()
        if (payload.isNotBlank() && payload != "[DONE]") frames += payload
        current.clear()
    }
    for (line in text.lineSequence()) {
        when {
            line.isBlank() -> flush()
            line.startsWith("data:") -> current += line.removePrefix("data:").trimStart()
        }
    }
    flush()
    return frames
}

internal fun MutableList<ModelEvent>.addThinking(text: String?, signature: String? = null) {
    if (!text.isNullOrBlank()) add(ModelEvent.ThinkingDelta(text, signature))
}

internal fun MutableList<ModelEvent>.addText(text: String?) {
    if (!text.isNullOrBlank()) add(ModelEvent.TextDelta(text))
}

internal fun MutableList<ModelEvent>.addUsage(delta: ModelEvent.UsageDelta?) {
    if (delta != null) add(delta)
}

internal fun String.toThinkingEvent(): ModelEvent.ThinkingDelta? =
    takeIf { it.isNotBlank() }?.let(ModelEvent::ThinkingDelta)

internal fun String.toTextEvent(): ModelEvent.TextDelta? =
    takeIf { it.isNotBlank() }?.let(ModelEvent::TextDelta)

/** A streamed piece of text as it came: a line break or a space between words is part of the text. */
internal fun String.toTextDelta(): ModelEvent.TextDelta? = takeIf { it.isNotEmpty() }?.let(ModelEvent::TextDelta)

/** A streamed piece of thinking as it came, its line breaks too. */
internal fun String.toThinkingDelta(): ModelEvent.ThinkingDelta? = takeIf { it.isNotEmpty() }?.let(ModelEvent::ThinkingDelta)

internal fun JsonArray.firstObject(): JsonObject? =
    firstOrNull() as? JsonObject

internal fun JsonObject.obj(name: String): JsonObject? =
    this[name] as? JsonObject

internal fun JsonObject.array(name: String): JsonArray? =
    this[name] as? JsonArray

internal fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.int(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull

internal fun JsonElement?.nonNegativeLongOrNull(): Long? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.longOrNull?.takeIf { it >= 0L }
}

internal fun JsonObject.nonNegativeLong(name: String): Long? =
    this[name].nonNegativeLongOrNull()

internal fun JsonObject.rawOrString(name: String): String? =
    string(name) ?: this[name]?.toString()

@InternalAgentRuntimeApi
fun JsonObject.modelUsageDelta(): ModelEvent.UsageDelta? {
    // Chat Completions calls it prompt_tokens_details, the Responses API input_tokens_details.
    val promptDetails = obj("prompt_tokens_details")
    val inputDetails = obj("input_tokens_details")
    val completionDetails = obj("completion_tokens_details")
    val outputDetails = obj("output_tokens_details")
    val anthropicCacheRead = clampedCounter("cache_read_input_tokens")
    val anthropicCacheWrite = clampedCounter("cache_creation_input_tokens")
    val cacheRead = clampedCounter("prompt_cache_hit_tokens")
        ?: anthropicCacheRead
        ?: promptDetails?.clampedCounter("cached_tokens")
        ?: inputDetails?.clampedCounter("cached_tokens")
        ?: 0L
    val rawCacheWrite = clampedCounter("prompt_cache_miss_tokens")
        ?: anthropicCacheWrite
        ?: promptDetails?.clampedCounter("cache_write_tokens")
        ?: inputDetails?.clampedCounter("cache_write_tokens")
        ?: 0L
    val cacheWrite = rawCacheWrite.coerceAtMost(MAX_USAGE_TOKENS - cacheRead)
    val rawInput = clampedCounter("prompt_tokens", "input_tokens") ?: 0L
    // Anthropic reports input_tokens excluding cache_read/cache_creation. OpenAI-compatible
    // and DeepSeek already include cached tokens inside prompt/input_tokens.
    val anthropicExclusiveCache = anthropicCacheRead != null || anthropicCacheWrite != null
    val cacheSubtotal = cacheRead + cacheWrite
    val inputTokens = if (anthropicExclusiveCache) {
        (rawInput + cacheSubtotal).coerceAtMost(MAX_USAGE_TOKENS).toInt()
    } else {
        maxOf(rawInput, cacheSubtotal).toInt()
    }
    val outputTokens = (clampedCounter("completion_tokens", "output_tokens") ?: 0L).toInt()
    val reasoningTokens = (completionDetails?.clampedCounter("reasoning_tokens")
        ?: outputDetails?.clampedCounter("reasoning_tokens")
        ?: clampedCounter("reasoning_tokens", "thinking_tokens")
        ?: 0L).toInt()
    return ModelEvent.UsageDelta(
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        reasoningTokens = reasoningTokens,
        cacheReadTokens = cacheRead.toInt(),
        cacheWriteTokens = cacheWrite.toInt(),
    ).takeIf {
        it.inputTokens > 0 || it.outputTokens > 0 || it.reasoningTokens > 0 ||
            it.cacheReadTokens > 0 || it.cacheWriteTokens > 0
    }
}

private fun JsonObject.clampedCounter(vararg names: String): Long? =
    names.firstNotNullOfOrNull { nonNegativeLong(it)?.coerceAtMost(MAX_USAGE_TOKENS) }

internal fun JsonObject.modelResponseMetadata(): ModelResponseMetadata? {
    val model = string("model")
        ?: obj("response")?.string("model")
        ?: obj("message")?.string("model")
    val systemFingerprint = string("system_fingerprint")
        ?: obj("response")?.string("system_fingerprint")
        ?: obj("message")?.string("system_fingerprint")
    return ModelResponseMetadata(
        model = model.orEmpty(),
        systemFingerprint = systemFingerprint.orEmpty(),
    ).takeIf { it.model.isNotBlank() || it.systemFingerprint.isNotBlank() }
}

private const val NEWLINE_BYTE = 10.toByte()
private const val MAX_PROVIDER_ERROR_BODY_BYTES = 4096
private const val MAX_USAGE_TOKENS = Int.MAX_VALUE.toLong()
