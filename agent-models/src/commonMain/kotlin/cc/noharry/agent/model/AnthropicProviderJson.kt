@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelResponseMetadata

internal fun anthropicRequest(
    apiKey: String,
    baseUrl: String,
    model: String,
    request: ModelRequest,
    stream: Boolean = false,
    serverSideSearch: Boolean = false,
    searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL,
    promptCaching: Boolean = false,
    maxOutputTokens: Int? = null,
    reasoningEffort: String? = null,
): HttpRequest = providerRequest(
    url = endpoint(baseUrl, "/messages"),
    headers = mapOf(
        "x-api-key" to apiKey,
        "anthropic-version" to ANTHROPIC_VERSION,
    ) + toolChangesBeta(request),
    body = buildJsonObject {
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        val options = request.modelRef.providerOptions(ANTHROPIC_PROVIDER_NAME, model, effectiveEffort)
        put("model", model)
        put("max_tokens", outputTokens(model, options, maxOutputTokens))
        put("stream", stream)
        // Automatic caching: the API marks the last cacheable block and moves the mark as the conversation grows.
        if (promptCaching) put("cache_control", buildJsonObject { put("type", "ephemeral") })
        putAnthropicThinking(options)
        request.system?.takeIf { it.isNotBlank() }?.let { put("system", it) }
        putAnthropicMessages(request)
        putAnthropicTools(request.tools, serverSideSearch, searchCapability)
    },
)

/**
 * Older Claude: `thinking: { type: enabled, budget_tokens }`.
 * Adaptive Claude: `thinking: { type: adaptive }` + `output_config: { effort }`.
 * DeepSeek Anthropic-compatible: `thinking: { type: enabled|disabled }` +
 * `output_config: { effort }` when enabled (not budget_tokens).
 */
private fun JsonObjectBuilder.putAnthropicThinking(options: ProviderRequestOptions) {
    val thinkingType = options.thinkingType
    if (thinkingType != null) {
        put("thinking", buildJsonObject {
            put("type", thinkingType)
            if (options.summarizedThinking) put("display", "summarized")
        })
        if (thinkingType != THINKING_TYPE_DISABLED) {
            options.reasoningEffort?.let { effort ->
                put("output_config", buildJsonObject { put("effort", effort) })
            }
        }
        return
    }
    options.thinkingBudgetTokens?.let { budget ->
        put("thinking", buildJsonObject {
            put("type", "enabled")
            put("budget_tokens", budget)
        })
    }
}

/**
 * [textToolCalls]: the model may write tool calls as DeepSeek's DSML markup in its text (DeepSeek on its Anthropic
 * endpoint does), which then become tool calls; any other model's text is its text.
 */
internal fun anthropicEvents(response: HttpResponse, textToolCalls: Boolean = false): List<ModelEvent> {
    requireProviderSuccess(ANTHROPIC_PROVIDER_NAME, response)
    val root = parseProviderObject(ANTHROPIC_PROVIDER_NAME, response.body.decodeToString())
    root.checkAnthropicFailure()
    return buildList {
        root.modelResponseMetadata()?.let { add(it) }
        addUsage(root.obj("usage")?.modelUsageDelta())
        for (block in root.array("content").orEmpty()) {
            val item = block as? JsonObject ?: continue
            when (item.string("type")) {
                "thinking" -> {
                    val sig = item.string("signature")?.takeIf { it.isNotBlank() }
                    addThinking(item.string("thinking"), sig)
                }
                "text" -> if (textToolCalls) addAll(anthropicTextEvents(item.string("text"))) else item.string("text")?.toTextEvent()?.let(::add)
                "tool_use" -> add(anthropicToolCall(item))
                "server_tool_use" -> add(anthropicServerToolUse(item))
                "web_search_tool_result" -> add(anthropicWebSearchResult(item))
            }
        }
    }
}

/** As [anthropicEvents]; text streams as it comes unless [textToolCalls], when each text block is read whole first. */
internal fun anthropicStreamEvents(events: Flow<HttpEvent>, textToolCalls: Boolean = false): Flow<ModelEvent> = flow {
    val state = AnthropicStreamState(textToolCalls)
    try {
        providerSseEvents(ANTHROPIC_PROVIDER_NAME, events, includeEmptyNamedEvents = true)
            .transformWhile { event -> state.handle(event, this) }
            .collect { emit(it) }
    } catch (error: ModelClientException) {
        currentCoroutineContext().ensureActive()
        // Post-message_stop transport teardown (e.g. socket reset) cannot invalidate an already-stopped message.
        if (!state.stopped || error.code != RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED) throw error
    }
    state.finish(this)
}

private class AnthropicStreamState(
    private val textToolCalls: Boolean,
) {
    private val openBlocks = mutableSetOf<Int>()
    private val blocks = mutableMapOf<Int, AnthropicBlockAccumulator>()
    private val textBlocks = mutableMapOf<Int, StringBuilder>()
    private val usage = AnthropicStreamUsage()
    // Tracks the latest thinking signature seen so far for this stream.
    // Anthropic sends it via content_block_start (empty) then signature_delta.
    private var thinkingSignature: String? = null
    private var lastMetadata: ModelResponseMetadata? = null
    var stopped: Boolean = false
        private set

    suspend fun handle(event: ProviderSseEvent, collector: FlowCollector<ModelEvent>): Boolean {
        if (event.data.isBlank()) return handleEmptyDataEvent(event.name)
        val item = parseAnthropicStreamItem(event)
        item.checkAnthropicFailure(event.name)
        item.modelResponseMetadata()
            ?.takeIf { it != lastMetadata }
            ?.let {
                collector.emit(it)
                lastMetadata = it
            }
        // message_start nests usage under message; later deltas put usage at root.
        (item.obj("usage") ?: item.obj("message")?.obj("usage"))?.let(usage::record)
        val type = item.string("type") ?: event.name
        if (event.name == "message_stop" || type == "message_stop") {
            requireCompletedBlocks()
            stopped = true
            return false
        }
        handleContentBlock(type, item, collector)
        return true
    }

    suspend fun finish(collector: FlowCollector<ModelEvent>) {
        requireCompletedBlocks()
        usage.finish()?.let { collector.emit(it) }
    }

    private fun handleEmptyDataEvent(eventName: String?): Boolean = when (eventName) {
        "error" -> throw providerResponseFailure(
            ANTHROPIC_PROVIDER_NAME,
            RuntimeErrorCode.PROVIDER_SERVER_ERROR,
            "Stream error event.",
        )
        "message_stop" -> {
            requireCompletedBlocks()
            stopped = true
            false
        }
        "ping" -> true
        else -> true
    }

    private suspend fun handleContentBlock(
        type: String?,
        item: JsonObject,
        collector: FlowCollector<ModelEvent>,
    ) {
        when (type) {
            "content_block_start" -> {
                item.int("index")?.let { openBlocks += it }
                captureThinkingSignature(item)?.let { thinkingSignature = it }
                if (textToolCalls) startAnthropicTextBlock(item, textBlocks)
                startAnthropicBlock(item, blocks)?.let { collector.emit(it) }
            }
            "content_block_delta" -> {
                val delta = item.obj("delta")
                if (delta?.string("type") == "signature_delta") {
                    delta.string("signature")?.takeIf { it.isNotBlank() }?.let { sig ->
                        thinkingSignature = sig
                        // The signature closes a thinking block, after its last thinking_delta: an empty delta carries
                        // it, or the round never learns it and the next request sends the block back unsigned.
                        collector.emit(ModelEvent.ThinkingDelta(text = "", signature = sig))
                    }
                }
                appendAnthropicTextDelta(item, textBlocks)
                appendAnthropicDelta(item, blocks, textBlocks, thinkingSignature)?.let { collector.emit(it) }
            }
            "content_block_stop" -> {
                item.int("index")?.let { openBlocks -= it }
                stopAnthropicTextBlock(item, textBlocks).forEach { collector.emit(it) }
                stopAnthropicBlock(item, blocks)?.let { collector.emit(it) }
            }
        }
    }

    private fun requireCompletedBlocks() {
        if (openBlocks.isNotEmpty() || blocks.isNotEmpty() || textBlocks.isNotEmpty()) {
            throw providerMalformedResponse(
                ANTHROPIC_PROVIDER_NAME,
                IllegalStateException("Anthropic stream ended with unfinished content blocks."),
            )
        }
    }
}

private fun parseAnthropicStreamItem(event: ProviderSseEvent): JsonObject {
    if (event.name == "error") {
        val parsed = try {
            parseObject(event.data)
        } catch (_: RuntimeException) {
            null
        }
        return parsed ?: throw providerResponseFailure(
            ANTHROPIC_PROVIDER_NAME,
            RuntimeErrorCode.PROVIDER_SERVER_ERROR,
            event.data,
        )
    }
    return parseProviderObject(ANTHROPIC_PROVIDER_NAME, event.data)
}

/** Anthropic and compatible gateways can emit SSE error frames inside HTTP 200 streams. */
private fun JsonObject.checkAnthropicFailure(eventName: String? = null) {
    if (eventName != "error" && string("type") != "error") return
    val error = this["error"]?.takeUnless { it is JsonNull }
    val fields = error as? JsonObject ?: this
    val errorType = fields.string("type")?.takeUnless { fields === this && it == "error" }
    val errorCode = fields.string("code") ?: string("code")
    val message = fields.string("message")
        ?: (error as? JsonPrimitive)?.contentOrNull
        ?: string("message")
    val detail = listOfNotNull(errorType ?: errorCode, message).distinct().joinToString(" ")
    val mappedCode = anthropicErrorCode(errorType, errorCode)
    if (mappedCode != null) {
        throw providerResponseFailure(ANTHROPIC_PROVIDER_NAME, mappedCode, detail)
    }
    val status = (fields.string("status_code") ?: string("status_code"))?.toIntOrNull()
    if (status != null && status in 400..599) {
        throw providerHttpFailure(ANTHROPIC_PROVIDER_NAME, status, detail.encodeToByteArray())
    }
    throw providerResponseFailure(ANTHROPIC_PROVIDER_NAME, RuntimeErrorCode.PROVIDER_SERVER_ERROR, detail)
}

private fun anthropicErrorCode(vararg candidates: String?): RuntimeErrorCode? {
    for (candidate in candidates) {
        when (candidate?.lowercase()) {
            "authentication_error", "permission_error", "invalid_api_key" ->
                return RuntimeErrorCode.PROVIDER_AUTH_FAILED
            "billing_error", "insufficient_quota" ->
                return RuntimeErrorCode.PROVIDER_QUOTA_EXCEEDED
            "rate_limit_error", "rate_limit_exceeded" ->
                return RuntimeErrorCode.PROVIDER_RATE_LIMITED
            "context_length_exceeded" ->
                return RuntimeErrorCode.PROVIDER_CONTEXT_WINDOW_EXCEEDED
            "invalid_request_error", "not_found_error", "request_too_large", "invalid_prompt" ->
                return RuntimeErrorCode.PROVIDER_HTTP_ERROR
            "timeout_error", "timeout" ->
                return RuntimeErrorCode.PROVIDER_TIMEOUT
            "overloaded_error", "engine_overloaded_error", "api_error", "server_error" ->
                return RuntimeErrorCode.PROVIDER_SERVER_ERROR
        }
    }
    return null
}

private fun captureThinkingSignature(item: JsonObject): String? {
    val block = item.obj("content_block") ?: return null
    if (block.string("type") != "thinking") return null
    // Return the signature even if empty — some gateways (DeepSeek) send
    // an empty signature but still require the thinking block to be echoed.
    return block.string("signature") ?: ""
}

private fun JsonObjectBuilder.putAnthropicTools(
    tools: List<ModelTool>,
    serverSideSearch: Boolean,
    searchCapability: ServerSideSearchCapability,
) {
    // A host's own web_search tool takes the name; two tools of one name are refused.
    val serverSearch = serverSideSearch && searchCapability == ServerSideSearchCapability.ANTHROPIC_SERVER_TOOL &&
        tools.none { it.name == ANTHROPIC_WEB_SEARCH_TOOL_NAME }
    if (tools.isEmpty() && !serverSearch) return
    putJsonArray("tools") {
        if (serverSearch) {
            add(buildJsonObject {
                put("type", ANTHROPIC_WEB_SEARCH_TOOL_TYPE)
                put("name", ANTHROPIC_WEB_SEARCH_TOOL_NAME)
            })
        }
        for (tool in tools) {
            add(buildJsonObject {
                put("name", tool.name)
                tool.description.takeIf { it.isNotBlank() }?.let { put("description", it) }
                put("input_schema", parseObjectOrEmpty(tool.schemaJson))
                if (tool.deferred) put("defer_loading", true)
            })
        }
    }
}

private const val ANTHROPIC_WEB_SEARCH_TOOL_TYPE = "web_search_20250305"
private const val ANTHROPIC_WEB_SEARCH_TOOL_NAME = "web_search"

private fun JsonObjectBuilder.putAnthropicMessages(request: ModelRequest) {
    putJsonArray("messages") {
        // A load naming a tool the request does not declare would fail the whole request; such a load is left out.
        val declared = request.tools.mapTo(hashSetOf()) { it.name }
        for (merged in request.messages.withMergedSystemUpdates()) {
            val message = merged.copy(toolAdditions = merged.toolAdditions.filter { it in declared })
            if (message.role == "system" && message.content.isBlank() && message.toolAdditions.isEmpty()) continue
            add(buildJsonObject {
                when {
                    message.role == "system" -> {
                        put("role", "system")
                        putSystemUpdateContent(message)
                    }
                    message.isAssistantToolCall() -> {
                        put("role", "assistant")
                        putJsonArray("content") {
                            anthropicThinkingBlock(message)?.let(::add)
                            message.content.ifBlank { message.assistantText }.takeIf { it.isNotBlank() }?.let { said ->
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", said)
                                })
                            }
                            add(buildJsonObject {
                                put("type", "tool_use")
                                put("id", message.toolCallId)
                                put("name", message.toolName)
                                put("input", parseObjectOrEmpty(message.toolArgumentsJson ?: "{}"))
                            })
                        }
                    }
                    message.isToolResult() -> {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "tool_result")
                                put("tool_use_id", message.toolCallId)
                                putAnthropicContent(message)
                            })
                        }
                    }
                    else -> {
                        put("role", message.role)
                        putAnthropicContent(message)
                    }
                }
            })
        }
    }
}

private fun JsonObjectBuilder.putAnthropicContent(message: ModelMessage) {
    if (message.images.isEmpty() && anthropicThinkingBlock(message) == null) {
        put("content", message.content)
        return
    }
    putJsonArray("content") {
        anthropicThinkingBlock(message)?.let(::add)
        message.content.takeIf { it.isNotBlank() }?.let { text ->
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }
        for (image in message.images) {
            add(buildJsonObject {
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", image.mediaType)
                    put("data", image.base64Data())
                })
            })
        }
    }
}

/** Signed thinking is replayed verbatim; compatible gateways may use an empty signature. */
private fun anthropicThinkingBlock(message: ModelMessage): JsonObject? {
    if (message.role != "assistant") return null
    val reasoning = message.reasoningContent?.takeIf { it.isNotBlank() } ?: return null
    return buildJsonObject {
        put("type", "thinking")
        put("thinking", reasoning)
        put("signature", message.thinkingSignature ?: "")
    }
}

private fun anthropicToolCall(item: JsonObject): ModelEvent.ToolCall =
    ModelEvent.ToolCall(
        id = item.string("id") ?: "anthropic-tool-call",
        name = item.string("name") ?: "unknown_tool",
        argumentsJson = item["input"]?.toString() ?: "{}",
    )

private fun anthropicServerToolUse(item: JsonObject): ModelEvent.SearchActivity =
    ModelEvent.SearchActivity(
        provider = ANTHROPIC_PROVIDER_NAME,
        queryPreview = item.obj("input")?.string("query").orEmpty(),
    )

private fun anthropicWebSearchResult(item: JsonObject): ModelEvent.SearchActivity =
    ModelEvent.SearchActivity(
        provider = ANTHROPIC_PROVIDER_NAME,
        resultCount = item.array("content")?.size,
    )

private fun startAnthropicBlock(
    item: JsonObject,
    blocks: MutableMap<Int, AnthropicBlockAccumulator>,
): ModelEvent? {
    val index = item.int("index") ?: return null
    val block = item.obj("content_block") ?: return null
    return when (block.string("type")) {
        "thinking" -> block.string("thinking")?.toThinkingEvent()
        "text" -> block.string("text")?.toTextEvent()
        "tool_use" -> {
            // Stream starts with empty input {}; accumulate input_json_delta until stop.
            blocks[index] = AnthropicBlockAccumulator(
                id = block.string("id") ?: "anthropic-tool-call",
                name = block.string("name") ?: "unknown_tool",
                input = StringBuilder(block["input"]?.toString()?.takeIf { it != "{}" } ?: ""),
                kind = AnthropicBlockKind.CLIENT_TOOL,
            )
            null
        }
        "server_tool_use" -> {
            // Same streaming shape as tool_use: input arrives via input_json_delta.
            // Emitting SearchActivity here would lose the query (often still {}).
            blocks[index] = AnthropicBlockAccumulator(
                id = block.string("id") ?: "anthropic-server-tool",
                name = block.string("name") ?: "web_search",
                input = StringBuilder(block["input"]?.toString()?.takeIf { it != "{}" } ?: ""),
                kind = AnthropicBlockKind.SERVER_TOOL,
            )
            null
        }
        "web_search_tool_result" -> anthropicWebSearchResult(block)
        else -> null
    }
}

private fun appendAnthropicDelta(
    item: JsonObject,
    blocks: MutableMap<Int, AnthropicBlockAccumulator>,
    textBlocks: MutableMap<Int, StringBuilder>,
    thinkingSignature: String?,
): ModelEvent? {
    val index = item.int("index") ?: return null
    val delta = item.obj("delta") ?: return null
    return when (delta.string("type")) {
        "thinking_delta" -> delta.string("thinking")?.let { text ->
            ModelEvent.ThinkingDelta(text = text, signature = thinkingSignature)
        }
        "text_delta" -> if (index in textBlocks) null else delta.string("text")?.toTextDelta()
        "input_json_delta" -> {
            blocks[index]?.input?.append(delta.string("partial_json") ?: "")
            null
        }
        else -> null
    }
}

private fun stopAnthropicBlock(
    item: JsonObject,
    blocks: MutableMap<Int, AnthropicBlockAccumulator>,
): ModelEvent? {
    val index = item.int("index") ?: return null
    return blocks.remove(index)?.toEvent()
}

private enum class AnthropicBlockKind {
    CLIENT_TOOL,
    SERVER_TOOL,
}

private data class AnthropicBlockAccumulator(
    val id: String,
    val name: String,
    val input: StringBuilder,
    val kind: AnthropicBlockKind = AnthropicBlockKind.CLIENT_TOOL,
) {
    fun toEvent(): ModelEvent =
        when (kind) {
            AnthropicBlockKind.CLIENT_TOOL ->
                ModelEvent.ToolCall(id, name, input.toString().ifBlank { "{}" })
            AnthropicBlockKind.SERVER_TOOL ->
                ModelEvent.SearchActivity(
                    provider = ANTHROPIC_PROVIDER_NAME,
                    queryPreview = serverToolQueryPreview(input.toString()),
                )
        }
}

/** Prefer `query` field from accumulated server tool JSON; fall back to raw input. */
private fun serverToolQueryPreview(inputJson: String): String {
    val raw = inputJson.trim().ifBlank { return "" }
    val parsed = runCatching {
        Json.parseToJsonElement(raw) as? JsonObject
    }.getOrNull()
    val query = parsed?.string("query")?.trim().orEmpty()
    return query.ifBlank { raw.takeIf { it != "{}" }.orEmpty() }
}

private fun startAnthropicTextBlock(
    item: JsonObject,
    textBlocks: MutableMap<Int, StringBuilder>,
) {
    val index = item.int("index") ?: return
    val block = item.obj("content_block") ?: return
    if (block.string("type") != "text") return
    textBlocks[index] = StringBuilder(block.string("text").orEmpty())
}

private fun appendAnthropicTextDelta(
    item: JsonObject,
    textBlocks: MutableMap<Int, StringBuilder>,
) {
    val index = item.int("index") ?: return
    val delta = item.obj("delta") ?: return
    if (delta.string("type") != "text_delta") return
    val target = textBlocks[index] ?: return
    target.append(delta.string("text").orEmpty())
}

private fun stopAnthropicTextBlock(
    item: JsonObject,
    textBlocks: MutableMap<Int, StringBuilder>,
): List<ModelEvent> {
    val index = item.int("index") ?: return emptyList()
    val text = textBlocks.remove(index)?.toString() ?: return emptyList()
    return anthropicTextEvents(text)
}

private fun anthropicTextEvents(text: String?): List<ModelEvent> {
    val value = text?.takeIf { it.isNotBlank() } ?: return emptyList()
    return parseDsmlToolCalls(value).ifEmpty { listOf(ModelEvent.TextDelta(value)) }
}

private fun parseDsmlToolCalls(text: String): List<ModelEvent.ToolCall> {
    if (!text.contains(DSML_TOKEN) || !text.contains(DSML_TOOL_CALLS)) return emptyList()
    return DSML_INVOKE_REGEX.findAll(text).mapNotNull { match ->
        val name = match.groupValues[1].takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val body = match.groupValues[2]
        val arguments = buildJsonObject {
            DSML_PARAMETER_REGEX.findAll(body).forEach { parameter ->
                val parameterName = parameter.groupValues[1].takeIf { it.isNotBlank() } ?: return@forEach
                val stringFlag = parameter.groupValues[2].lowercase()
                val rawValue = parameter.groupValues[3]
                if (put(parameterName, dsmlParameterValue(rawValue, stringFlag == "true")) != null) {
                    throw providerMalformedResponse(ANTHROPIC_PROVIDER_NAME, IllegalArgumentException("Duplicate tool parameter."))
                }
            }
        }
        ModelEvent.ToolCall(
            id = "dsml-$name-${match.range.first}",
            name = name,
            argumentsJson = arguments.toString(),
        )
    }.toList()
}

private fun dsmlParameterValue(value: String, forceString: Boolean): JsonElement {
    val trimmed = value.trim()
    if (forceString) return JsonPrimitive(trimmed)
    if (hasDuplicateJsonKeys(trimmed)) {
        throw providerMalformedResponse(ANTHROPIC_PROVIDER_NAME, IllegalArgumentException("Duplicate tool parameter key."))
    }
    return runCatching { DSML_JSON.parseToJsonElement(trimmed) }
        .getOrElse { JsonPrimitive(trimmed) }
}

private const val ANTHROPIC_VERSION = "2023-06-01"
private const val DEFAULT_MAX_TOKENS = 16_000
private const val MIN_ANSWER_TOKENS = 1_024
private const val ANTHROPIC_PROVIDER_NAME = "Anthropic"
private const val DSML_TOKEN = "DSML"
private const val DSML_TOOL_CALLS = "tool_calls"
private val DSML_INVOKE_REGEX = Regex(
    """<[^>]*invoke\s+name="([^"]+)"[^>]*>([\s\S]*?)</[^>]*invoke>""",
)
private val DSML_PARAMETER_REGEX = Regex(
    """<[^>]*parameter\s+name="([^"]+)"(?:\s+string="([^"]+)")?[^>]*>([\s\S]*?)</[^>]*parameter>""",
)
private val DSML_JSON = Json { ignoreUnknownKeys = true }

/**
 * What [anthropicRequest] sends that its request does not show, in one line (`ModelClient.wireProfile`): the model id,
 * `max_tokens` for this request, the server-side search setting, prompt caching and streaming.
 */
internal fun anthropicWireProfile(
    model: String,
    request: ModelRequest,
    stream: Boolean,
    serverSideSearch: Boolean,
    searchCapability: ServerSideSearchCapability,
    promptCaching: Boolean,
    maxOutputTokens: Int?,
    reasoningEffort: String? = null,
): String {
    val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
    val options = request.modelRef.providerOptions(ANTHROPIC_PROVIDER_NAME, model, effectiveEffort)
    val limit = outputTokens(model, options, maxOutputTokens)
    val variant = buildJsonObject { putAnthropicThinking(options) }
    return "anthropic model=$model max_tokens=$limit search=${wireSearch(serverSideSearch, searchCapability)} " +
        "cache=$promptCaching stream=$stream variant=$variant"
}

/**
 * `max_tokens`, which the Messages API requires. The host's [maxOutputTokens] is sent as it is, raised only to leave a
 * thinking budget room for an answer. Without it: the model's own limit where the runtime knows one, else
 * [DEFAULT_MAX_TOKENS], with a thinking budget on top. An adaptive Claude's thinking counts against it as well.
 */
private fun outputTokens(model: String, options: ProviderRequestOptions, maxOutputTokens: Int?): Int {
    val thinkingBudget = options.thinkingBudgetTokens ?: 0
    if (maxOutputTokens != null) {
        return if (thinkingBudget == 0) maxOutputTokens else maxOf(maxOutputTokens, thinkingBudget + MIN_ANSWER_TOKENS)
    }
    return (modelOutputTokenLimit(model) ?: DEFAULT_MAX_TOKENS) + thinkingBudget
}

/**
 * DeepSeek's mid-conversation updates: a system message in history (a context or rule update) and `tool_addition`
 * blocks loading deferred tools. Consecutive updates go out as one system message, as the endpoint expects them
 * between a user or tool-result turn and the next assistant turn.
 */
private fun List<ModelMessage>.withMergedSystemUpdates(): List<ModelMessage> {
    val merged = mutableListOf<ModelMessage>()
    for (message in this) {
        val previous = merged.lastOrNull()
        if (message.role == "system" && previous?.role == "system" && message.images.isEmpty() && previous.images.isEmpty()) {
            merged[merged.lastIndex] = previous.copy(
                content = listOf(previous.content, message.content).filter { it.isNotBlank() }.joinToString("\n\n"),
                toolAdditions = previous.toolAdditions + message.toolAdditions,
            )
        } else {
            merged += message
        }
    }
    return merged
}

private fun JsonObjectBuilder.putSystemUpdateContent(message: ModelMessage) {
    if (message.toolAdditions.isEmpty()) {
        put("content", message.content)
        return
    }
    putJsonArray("content") {
        anthropicThinkingBlock(message)?.let(::add)
        message.content.takeIf { it.isNotBlank() }?.let { text ->
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }
        for (name in message.toolAdditions) {
            add(buildJsonObject {
                put("type", "tool_addition")
                put("tool", buildJsonObject {
                    put("type", "tool_reference")
                    put("name", name)
                })
            })
        }
    }
}

private fun toolChangesBeta(request: ModelRequest): Map<String, String> =
    if (request.messages.any { it.toolAdditions.isNotEmpty() } || request.tools.any { it.deferred }) {
        mapOf("anthropic-beta" to ANTHROPIC_TOOL_CHANGES_BETA)
    } else {
        emptyMap()
    }

private const val ANTHROPIC_TOOL_CHANGES_BETA = "mid-conversation-tool-changes-2026-07-01"
