@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package cc.noharry.agent.model

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelResponseMetadata
import kotlin.uuid.Uuid

@InternalAgentRuntimeApi
fun openAiRequest(
    apiKey: String,
    baseUrl: String,
    model: String,
    request: ModelRequest,
    stream: Boolean = false,
    serverSideSearch: Boolean = false,
    searchCapability: ServerSideSearchCapability = ServerSideSearchCapability.OPENAI_CHAT_OPTIONS,
    maxOutputTokens: Int? = null,
    reasoningEffort: String? = null,
): HttpRequest = providerRequest(
    url = endpoint(baseUrl, "/chat/completions"),
    headers = mapOf("Authorization" to "Bearer $apiKey"),
    body = buildJsonObject {
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        val options = request.modelRef.providerOptions(OPENAI_PROVIDER_NAME, model, effectiveEffort)
        put("model", model)
        // OpenAI's own API wants max_completion_tokens (its reasoning models refuse max_tokens); compatible services
        // and DeepSeek's own limit keep max_tokens.
        when {
            maxOutputTokens != null && isOpenAiApi(baseUrl) -> put("max_completion_tokens", maxOutputTokens)
            else -> (maxOutputTokens ?: modelOutputTokenLimit(model))?.let { put("max_tokens", it) }
        }
        put("stream", stream)
        if (stream) {
            put("stream_options", buildJsonObject { put("include_usage", true) })
        }
        putOpenAiVariant(options, baseUrl)
        putOpenAiServerSideSearch(serverSideSearch, searchCapability)
        putOpenAiMessages(request, model, options)
        putOpenAiTools(request.tools)
    },
)

internal fun openAiEvents(response: HttpResponse): List<ModelEvent> {
    requireProviderSuccess(OPENAI_PROVIDER_NAME, response)
    val root = parseProviderObject(OPENAI_PROVIDER_NAME, response.body.decodeToString())
    val message = root
        .array("choices")
        ?.firstObject()
        ?.obj("message")
    val usage = root.openAiUsageDelta()
    val metadata = root.modelResponseMetadata()
    if (message == null && usage == null && metadata == null) return emptyList()
    return buildList {
        metadata?.let { add(it) }
        addUsage(usage)
        if (message != null) {
            addThinking(message.string("reasoning_content"))
            addThinking(message.string("thinking"))
            addText(message.string("content"))
            addAll(openAiUrlCitationEvents(message))
            addAll(openAiToolCalls(message.array("tool_calls")))
        }
    }
}

internal fun openAiStreamEvents(events: Flow<HttpEvent>): Flow<ModelEvent> = flow {
    val toolCalls = linkedMapOf<Int, OpenAiToolCallAccumulator>()
    var lastMetadata: ModelResponseMetadata? = null
    providerSsePayloads(OPENAI_PROVIDER_NAME, events).collect { payload ->
        val root = parseProviderObject(OPENAI_PROVIDER_NAME, payload)
        root.modelResponseMetadata()
            ?.takeIf { it != lastMetadata }
            ?.let {
                emit(it)
                lastMetadata = it
            }
        root.openAiUsageDelta()?.let { emit(it) }
        val delta = root
            .array("choices")
            ?.firstObject()
            ?.obj("delta")
            ?: return@collect
        delta.string("reasoning_content")?.toThinkingDelta()?.let { emit(it) }
        delta.string("thinking")?.toThinkingDelta()?.let { emit(it) }
        delta.string("content")?.toTextDelta()?.let { emit(it) }
        collectOpenAiToolCallDeltas(delta.array("tool_calls"), toolCalls)
    }
    for (toolCall in toolCalls.values.mapNotNull { it.toEvent() }) {
        emit(toolCall)
    }
}

private fun JsonObjectBuilder.putOpenAiTools(tools: List<ModelTool>) {
    if (tools.isEmpty()) return
    putJsonArray("tools") {
        for (tool in tools) {
            add(buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", tool.name)
                    tool.description.takeIf { it.isNotBlank() }?.let { put("description", it) }
                    put("parameters", parseObjectOrEmpty(tool.schemaJson))
                })
            })
        }
    }
}

/**
 * What [openAiRequest] sends that its request does not show, in one line (`ModelClient.wireProfile`): the model id, the
 * output limit as the body names it, the server-side search setting and streaming.
 */
internal fun openAiWireProfile(
    baseUrl: String,
    model: String,
    request: ModelRequest,
    stream: Boolean,
    serverSideSearch: Boolean,
    searchCapability: ServerSideSearchCapability,
    maxOutputTokens: Int?,
    reasoningEffort: String? = null,
): String {
    val limit = when {
        maxOutputTokens != null && isOpenAiApi(baseUrl) -> "max_completion_tokens=$maxOutputTokens"
        else -> "max_tokens=" + ((maxOutputTokens ?: modelOutputTokenLimit(model))?.toString() ?: "none")
    }
    val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
    val variant = buildJsonObject { putOpenAiVariant(request.modelRef.providerOptions(OPENAI_PROVIDER_NAME, model, effectiveEffort), baseUrl) }
    return "openai-chat model=$model $limit search=${wireSearch(serverSideSearch, searchCapability)} stream=$stream variant=$variant"
}

/**
 * What the request's variant sends, as the registry maps it for this SDK ([providerOptions]): DeepSeek's `thinking.type`
 * (enabled or disabled; extra_body in its SDK, top level in raw HTTP) and `reasoning_effort`.
 */
private fun JsonObjectBuilder.putOpenAiVariant(options: ProviderRequestOptions, baseUrl: String) {
    options.thinkingType?.let { type ->
        put("thinking", buildJsonObject { put("type", type) })
    }
    options.openAiReasoningEffort(baseUrl)?.let { put("reasoning_effort", it) }
}

/** Both OpenAI endpoints on Ollama need an explicit effort to disable thinking. */
internal fun ProviderRequestOptions.openAiReasoningEffort(baseUrl: String): String? =
    reasoningEffort ?: "none".takeIf { thinkingType == THINKING_TYPE_DISABLED && isOllamaBaseUrl(baseUrl) }

private fun isOllamaBaseUrl(baseUrl: String): Boolean {
    val authority = parseUrlAuthority(baseUrl) ?: return false
    val host = authority.host.lowercase()
    return host == "ollama.com" || host.endsWith(".ollama.com") ||
        (authority.port == 11434 && (host == "localhost" || host == "127.0.0.1" || host == "[::1]"))
}

/** A client's server-side search setting as its wire profile states it: off, or on with the capability it uses. */
internal fun wireSearch(enabled: Boolean, capability: ServerSideSearchCapability): String =
    if (enabled) capability.wireName else "off"

private fun JsonObjectBuilder.putOpenAiServerSideSearch(
    enabled: Boolean,
    searchCapability: ServerSideSearchCapability,
) {
    if (enabled && searchCapability == ServerSideSearchCapability.OPENAI_CHAT_OPTIONS) {
        put("web_search_options", buildJsonObject { })
    }
}

private fun JsonObjectBuilder.putOpenAiMessages(request: ModelRequest, model: String, options: ProviderRequestOptions) {
    putJsonArray("messages") {
        request.system?.takeIf { it.isNotBlank() }?.let {
            add(buildJsonObject {
                put("role", "system")
                put("content", it)
            })
        }
        for (message in request.messages.withoutToolLoads()) {
            add(buildJsonObject {
                when {
                    message.isAssistantToolCall() -> putAssistantCall(message, assistantReasoningContent(message, model, options))
                    message.isToolResult() -> {
                        put("role", "tool")
                        put("tool_call_id", message.toolCallId)
                        put("content", message.content)
                    }
                    else -> {
                        put("role", message.role)
                        putOpenAiContent(message)
                        if (message.role == "assistant" && !message.reasoningContent.isNullOrBlank()) {
                            assistantReasoningContent(message, model, options)?.let { put("reasoning_content", it) }
                        }
                    }
                }
            })
            message.toolResultImagesFollowUp()?.let { followUp ->
                add(buildJsonObject {
                    put("role", followUp.role)
                    putOpenAiContent(followUp)
                })
            }
        }
    }
}

private fun JsonObjectBuilder.putAssistantCall(message: ModelMessage, reasoningContent: String?) {
    put("role", "assistant")
    // What the model told the user alongside the call; null when it said nothing.
    val said = message.content.ifBlank { message.assistantText }.takeIf { it.isNotBlank() }
    when {
        reasoningContent != null -> {
            put("content", said.orEmpty())
            put("reasoning_content", reasoningContent)
        }
        said != null -> put("content", said)
        else -> put("content", JsonNull)
    }
    putJsonArray("tool_calls") {
        add(buildJsonObject {
            put("id", message.toolCallId)
            put("type", "function")
            put("function", buildJsonObject {
                put("name", message.toolName)
                put("arguments", message.toolArgumentsJson ?: "{}")
            })
        })
    }
}

private fun JsonObjectBuilder.putOpenAiContent(message: ModelMessage) {
    if (message.images.isEmpty()) {
        put("content", message.content)
        return
    }
    putJsonArray("content") {
        message.content.takeIf { it.isNotBlank() }?.let { text ->
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        }
        for (image in message.images) {
            add(buildJsonObject {
                put("type", "image_url")
                put("image_url", buildJsonObject {
                    put("url", image.dataUrl())
                    put("detail", image.detail)
                })
            })
        }
    }
}

private fun assistantReasoningContent(
    message: ModelMessage,
    model: String,
    options: ProviderRequestOptions,
): String? {
    // Thinking disabled: do not invent/replay reasoning_content (DeepSeek thinking mode off).
    if (options.thinkingType == THINKING_TYPE_DISABLED) return null
    if (!shouldReplayReasoningContent(model)) return null
    return message.reasoningContent?.takeIf { it.isNotBlank() } ?: REASONING_REPLAY_PLACEHOLDER
}

private fun shouldReplayReasoningContent(model: String): Boolean {
    val lower = model.lowercase()
    return lower.contains("deepseek-v4") ||
        lower.startsWith("deepseek-chat") ||
        lower.startsWith("deepseek-reasoner") ||
        lower.contains("deepseek-r")
}

private fun openAiToolCalls(calls: JsonArray?): List<ModelEvent.ToolCall> =
    calls.orEmpty().mapIndexedNotNull { index, element ->
        val call = element as? JsonObject ?: return@mapIndexedNotNull null
        val function = call.obj("function") ?: return@mapIndexedNotNull null
        ModelEvent.ToolCall(
            id = call.string("id")?.takeIf(String::isNotBlank) ?: "openai-tool-call-${Uuid.random()}-$index",
            name = function.string("name") ?: return@mapIndexedNotNull null,
            argumentsJson = function.rawOrString("arguments") ?: "{}",
        )
    }

private fun openAiUrlCitationEvents(message: JsonObject): List<ModelEvent.SearchActivity> {
    val citations = message.array("annotations").urlCitationCount() +
        message.array("content")
            .orEmpty()
            .mapNotNull { it as? JsonObject }
            .sumOf { it.array("annotations").urlCitationCount() }
    return if (citations > 0) {
        listOf(ModelEvent.SearchActivity(provider = OPENAI_PROVIDER_NAME, resultCount = citations))
    } else {
        emptyList()
    }
}

private fun JsonArray?.urlCitationCount(): Int =
    orEmpty().count { element ->
        val item = element as? JsonObject ?: return@count false
        item.string("type") == "url_citation" || item.obj("url_citation") != null
    }

private fun collectOpenAiToolCallDeltas(
    calls: JsonArray?,
    accumulators: MutableMap<Int, OpenAiToolCallAccumulator>,
) {
    calls.orEmpty().forEachIndexed { fallbackIndex, element ->
        val call = element as? JsonObject ?: return@forEachIndexed
        val index = call.int("index") ?: fallbackIndex
        val accumulator = accumulators.getOrPut(index) { OpenAiToolCallAccumulator(id = "openai-tool-call-${Uuid.random()}-$index") }
        call.string("id")?.takeIf(String::isNotBlank)?.let { accumulator.id = it }
        val function = call.obj("function") ?: return@forEachIndexed
        function.string("name")?.let { accumulator.name = it }
        function.string("arguments")?.let { accumulator.arguments.append(it) }
    }
}

internal data class OpenAiToolCallAccumulator(
    var id: String,
    var name: String? = null,
    val arguments: StringBuilder = StringBuilder(),
) {
    fun toEvent(): ModelEvent.ToolCall? {
        val activeName = name ?: return null
        return ModelEvent.ToolCall(id, activeName, arguments.toString().ifBlank { "{}" })
    }
}

internal const val OPENAI_PROVIDER_NAME = "OpenAI"
private const val REASONING_REPLAY_PLACEHOLDER = "."

private fun JsonObject.openAiUsageDelta(): ModelEvent.UsageDelta? =
    obj("usage")?.modelUsageDelta() ?: modelUsageDelta()

/** OpenAI's own API, as opposed to a service that speaks its format. */
internal fun isOpenAiApi(baseUrl: String): Boolean = parseUrlAuthority(baseUrl)?.host == "api.openai.com"
