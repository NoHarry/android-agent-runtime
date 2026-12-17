package cc.noharry.agent.models.wire

import cc.noharry.agent.model.parseStrictProviderObject
import cc.noharry.agent.models.MODELS_JSON
import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.models.crypto.AwsSigV4Signer
import cc.noharry.agent.models.currentEpochMillis
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.models.encodePathSegment
import cc.noharry.agent.models.executeChecked
import cc.noharry.agent.models.resolveBedrockRegion
import cc.noharry.agent.models.streamChecked
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelResponseMetadata
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure-KMP wire client for Amazon Bedrock Converse & ConverseStream (`bedrock-converse-stream`).
 * Supports both Bedrock Bearer Token (`AWS_BEARER_TOKEN_BEDROCK`) and pure-Kotlin AWS SigV4 signing,
 * tool calls, multimodal images, reasoning blocks, cache points, and EventStream binary streaming.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class BedrockConverseModelClient(
    private val model: String,
    region: String = "",
    baseUrl: String = "",
    private val auth: ModelAuth,
    private val stream: Boolean = true,
    private val maxOutputTokens: Int? = null,
    private val promptCaching: Boolean = false,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val transport: HttpTransport = defaultAgentModelsHttpTransport(),
    private val clockMillis: () -> Long = ::currentEpochMillis,
) : ModelClient {
    private val region = resolveBedrockRegion(region, auth)
    private val baseUrl = baseUrl.ifBlank { defaultBedrockBaseUrl(this.region) }

    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    override fun wireProfile(request: ModelRequest): String =
        "bedrock-converse-stream model=$model region=$region stream=$stream " +
            "maxOutputTokens=${maxOutputTokens ?: "none"} promptCaching=$promptCaching"

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val httpReq = buildSignedHttpRequest(request)
        emit(ModelResponseMetadata(model = model))
        if (stream) {
            streamConverseEvents(httpReq) { emit(it) }
        } else {
            val resp = executeChecked("amazon-bedrock", transport, httpReq)
            emitConverseJson(decodeObject(resp.body)) { emit(it) }
        }
        emit(ModelEvent.Completed)
    }

    internal fun buildSignedHttpRequest(request: ModelRequest): HttpRequest {
        val action = if (stream) "converse-stream" else "converse"
        val url = "${baseUrl.trimEnd('/')}/model/${encodePathSegment(model)}/$action"
        val headers = LinkedHashMap<String, String>(extraHeaders.size + 3)
        headers.putAll(extraHeaders)
        headers["Content-Type"] = "application/json"
        if (stream) headers["Accept"] = "application/vnd.amazon.eventstream"
        val unsigned = HttpRequest("POST", url, headers, encodeRequestBody(request).toString().encodeToByteArray())
        return when (auth) {
            is ModelAuth.AwsSigV4 -> AwsSigV4Signer.sign(unsigned, auth.copy(region = region), "bedrock", clockMillis())
            is ModelAuth.Bearer -> unsigned.copy(headers = headers + ("Authorization" to "Bearer ${auth.token}"))
            is ModelAuth.ApiKey -> unsigned.copy(headers = headers + ("Authorization" to "Bearer ${auth.value}"))
            else -> unsigned
        }
    }

    internal fun encodeRequestBody(request: ModelRequest): JsonObject = buildJsonObject {
        val sys = collectSystemText(request)
        if (sys.isNotBlank()) {
            putJsonArray("system") {
                add(buildJsonObject { put("text", sys) })
                if (promptCaching) add(buildJsonObject { putJsonObject("cachePoint") { put("type", "default") } })
            }
        }
        put("messages", encodeMessages(request.messages))
        if (request.tools.isNotEmpty()) {
            putJsonObject("toolConfig") { put("tools", encodeTools(request.tools)) }
        }
        maxOutputTokens?.let { maxOut ->
            putJsonObject("inferenceConfig") { put("maxTokens", maxOut) }
        }
    }

    private fun collectSystemText(request: ModelRequest): String = buildList {
        request.system?.takeIf { it.isNotBlank() }?.let { add(it) }
        request.messages.filter { it.role == "system" && it.content.isNotBlank() }.forEach { add(it.content) }
    }.joinToString("\n\n")

    private fun encodeMessages(messages: List<ModelMessage>): JsonArray = buildJsonArray {
        val nonSystem = messages.filter { it.role != "system" }
        var i = 0
        while (i < nonSystem.size) {
            val msg = nonSystem[i]
            when (msg.role) {
                "assistant" -> {
                    val group = mutableListOf(msg)
                    while (i + 1 < nonSystem.size && nonSystem[i + 1].role == "assistant") group += nonSystem[++i]
                    add(encodeAssistantMessage(group))
                }
                "tool" -> {
                    val group = mutableListOf(msg)
                    while (i + 1 < nonSystem.size && nonSystem[i + 1].role == "tool") group += nonSystem[++i]
                    add(encodeToolResultsMessage(group))
                }
                else -> add(encodeUserMessage(msg))
            }
            i++
        }
    }

    private fun encodeUserMessage(msg: ModelMessage): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            if (msg.content.isNotEmpty() || msg.images.isEmpty()) add(buildJsonObject { put("text", msg.content) })
            msg.images.forEach { img -> add(encodeBedrockImage(img)) }
        }
    }

    private fun encodeAssistantMessage(group: List<ModelMessage>): JsonObject = buildJsonObject {
        put("role", "assistant")
        putJsonArray("content") {
            group.forEach { msg ->
                if (!msg.reasoningContent.isNullOrEmpty()) {
                    add(buildJsonObject {
                        putJsonObject("reasoningContent") {
                            putJsonObject("reasoningText") {
                                put("text", msg.reasoningContent!!)
                                msg.thinkingSignature?.takeIf { it.isNotBlank() }?.let { put("signature", it) }
                            }
                        }
                    })
                }
                val visible = if (msg.toolCallId.isNullOrBlank()) msg.content else msg.assistantText
                if (visible.isNotEmpty()) add(buildJsonObject { put("text", visible) })
                if (!msg.toolCallId.isNullOrBlank() && !msg.toolName.isNullOrBlank()) {
                    val argsObj = runCatching { MODELS_JSON.parseToJsonElement(msg.toolArgumentsJson ?: "{}") as? JsonObject }.getOrNull()
                        ?: JsonObject(emptyMap())
                    add(buildJsonObject {
                        putJsonObject("toolUse") {
                            put("toolUseId", msg.toolCallId!!)
                            put("name", msg.toolName!!)
                            put("input", argsObj)
                        }
                    })
                }
            }
        }
    }

    private fun encodeToolResultsMessage(group: List<ModelMessage>): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            group.forEach { msg ->
                add(buildJsonObject {
                    putJsonObject("toolResult") {
                        put("toolUseId", msg.toolCallId ?: "tool")
                        putJsonArray("content") {
                            if (msg.content.isNotEmpty() || msg.images.isEmpty()) add(buildJsonObject { put("text", msg.content) })
                            msg.images.forEach { img -> add(encodeBedrockImage(img)) }
                        }
                    }
                })
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeBedrockImage(img: ModelImage): JsonObject = buildJsonObject {
        val format = when (img.mediaType.lowercase()) {
            "image/jpeg" -> "jpeg"
            "image/webp" -> "webp"
            else -> "png"
        }
        putJsonObject("image") {
            put("format", format)
            putJsonObject("source") { put("bytes", Base64.encode(img.bytes)) }
        }
    }

    private fun encodeTools(tools: List<ModelTool>): JsonArray = buildJsonArray {
        tools.forEach { tool ->
            val schema = runCatching { MODELS_JSON.parseToJsonElement(tool.schemaJson) as? JsonObject }.getOrNull()
                ?: buildJsonObject { put("type", "object"); putJsonObject("properties") {} }
            add(buildJsonObject {
                putJsonObject("toolSpec") {
                    put("name", tool.name)
                    if (tool.description.isNotBlank()) put("description", tool.description)
                    putJsonObject("inputSchema") { put("json", schema) }
                }
            })
        }
    }

    private suspend fun streamConverseEvents(httpReq: HttpRequest, emit: suspend (ModelEvent) -> Unit) {
        val decoder = BedrockEventStreamDecoder()
        val state = BedrockStreamState()
        streamChecked("amazon-bedrock", transport, httpReq).collect { bytes ->
            decoder.feed(bytes).forEach { msg -> handleEventFrame(msg, state, emit) }
        }
        decoder.finish()
        state.finish().forEach { emit(it) }
    }

    private suspend fun handleEventFrame(
        msg: AwsEventStreamMessage,
        state: BedrockStreamState,
        emit: suspend (ModelEvent) -> Unit,
    ) {
        if (msg.messageType == "exception") {
            val detail = msg.payload.decodeToString()
            throw ModelClientException(RuntimeErrorCode.PROVIDER_SERVER_ERROR, true, "Bedrock ${msg.exceptionType}: $detail")
        }
        if (msg.messageType != "event") malformed()
        val body = decodeObject(msg.payload)
        if (state.stopped && msg.eventType != "metadata") malformed()
        when (msg.eventType) {
            "contentBlockStart" -> state.onBlockStart(body)
            "contentBlockDelta" -> state.onBlockDelta(body, emit)
            "contentBlockStop" -> state.onBlockStop(body)
            "messageStop" -> state.onMessageStop(body)
            "metadata" -> (body["usage"] as? JsonObject)?.let { emitUsage(it, emit) }
        }
    }

    private suspend fun emitConverseJson(root: JsonObject, emit: suspend (ModelEvent) -> Unit) {
        val message = (root["output"] as? JsonObject)?.get("message") as? JsonObject ?: malformed()
        val content = message["content"] as? JsonArray ?: malformed()
        val tools = mutableListOf<ModelEvent.ToolCall>()
        content.forEach { el ->
            val block = el as? JsonObject ?: malformed()
            (block["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.TextDelta(it)) }
            ((block["reasoningContent"] as? JsonObject)?.get("reasoningText") as? JsonObject)?.let { rt ->
                val text = (rt["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val sig = (rt["signature"] as? JsonPrimitive)?.contentOrNull
                if (text.isNotEmpty() || !sig.isNullOrBlank()) emit(ModelEvent.ThinkingDelta(text, sig))
            }
            block["toolUse"]?.let {
                val tool = it as? JsonObject ?: malformed()
                val args = tool["input"] as? JsonObject ?: malformed()
                tools += ModelEvent.ToolCall(tool.requiredString("toolUseId"), tool.requiredString("name"), args.toString())
            }
        }
        validateStop(root, tools.isNotEmpty())
        tools.forEach { emit(it) }
        (root["usage"] as? JsonObject)?.let { emitUsage(it, emit) }
    }

    private suspend fun emitUsage(usage: JsonObject, emit: suspend (ModelEvent) -> Unit) {
        val inp = (usage["inputTokens"] as? JsonPrimitive)?.intOrNull ?: 0
        val out = (usage["outputTokens"] as? JsonPrimitive)?.intOrNull ?: 0
        val cacheRead = (usage["cacheReadInputTokens"] as? JsonPrimitive)?.intOrNull ?: 0
        val cacheWrite = (usage["cacheWriteInputTokens"] as? JsonPrimitive)?.intOrNull ?: 0
        if (inp > 0 || out > 0 || cacheRead > 0 || cacheWrite > 0) {
            emit(ModelEvent.UsageDelta(inputTokens = inp, outputTokens = out, cacheReadTokens = cacheRead, cacheWriteTokens = cacheWrite))
        }
    }

    private class PendingToolBlock(val id: String, val name: String) {
        private var input: StringBuilder? = null

        fun append(fragment: String) {
            val buffer = input ?: StringBuilder().also { input = it }
            buffer.append(fragment)
        }

        fun finish(): ModelEvent.ToolCall {
            // Preserve the original arguments so duplicate-key checks still see exactly what the model sent.
            val args = input?.toString()?.also { parseObject(it) } ?: "{}"
            return ModelEvent.ToolCall(id, name, args)
        }
    }

    private class BedrockStreamState {
        private val pendingTools = mutableMapOf<Int, PendingToolBlock>()
        private val stoppedTools = mutableListOf<ModelEvent.ToolCall>()
        var stopped = false
            private set

        fun onBlockStart(body: JsonObject) {
            val idx = body.blockIndex()
            val start = body["start"] as? JsonObject ?: malformed()
            if ("toolUse" !in start) return
            val tool = start["toolUse"] as? JsonObject ?: malformed()
            if (idx in pendingTools) malformed()
            pendingTools[idx] = PendingToolBlock(tool.requiredString("toolUseId"), tool.requiredString("name"))
        }

        suspend fun onBlockDelta(body: JsonObject, emit: suspend (ModelEvent) -> Unit) {
            val idx = body.blockIndex()
            val delta = body["delta"] as? JsonObject ?: malformed()
            if (idx in pendingTools || "toolUse" in delta) {
                val tool = delta["toolUse"] as? JsonObject ?: malformed()
                val fragment = (tool["input"] as? JsonPrimitive)?.takeIf { it.isString } ?: malformed()
                val pending = pendingTools[idx] ?: malformed()
                pending.append(fragment.content)
                return
            }
            (delta["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.TextDelta(it)) }
            (delta["reasoningContent"] as? JsonObject)?.let { rc ->
                val txt = (rc["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val sig = (rc["signature"] as? JsonPrimitive)?.contentOrNull
                if (txt.isNotEmpty() || !sig.isNullOrBlank()) emit(ModelEvent.ThinkingDelta(txt, sig))
            }
        }

        fun onBlockStop(body: JsonObject) {
            val finished = pendingTools.remove(body.blockIndex()) ?: return
            stoppedTools += finished.finish()
        }

        fun onMessageStop(body: JsonObject) {
            if (pendingTools.isNotEmpty()) incomplete()
            validateStop(body, stoppedTools.isNotEmpty())
            stopped = true
        }

        // Release executable calls only after both the message and its final frame are complete.
        fun finish(): List<ModelEvent.ToolCall> {
            if (!stopped || pendingTools.isNotEmpty()) incomplete()
            return stoppedTools
        }

        private fun incomplete(): Nothing = throw ModelClientException(
            RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, true, "Bedrock stream ended before all stop events.",
        )
    }

    companion object {
        fun defaultBedrockBaseUrl(region: String): String =
            "https://bedrock-runtime.${region.trim().ifEmpty { "us-east-1" }}.amazonaws.com"
    }
}

private fun malformed(): Nothing = throw ModelClientException(
    RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, false, "Bedrock returned a malformed Converse response.",
)

private fun decodeObject(bytes: ByteArray): JsonObject = try {
    parseObject(bytes.decodeToString(throwOnInvalidSequence = true))
} catch (_: CharacterCodingException) {
    malformed()
}

@OptIn(InternalAgentRuntimeApi::class)
private fun parseObject(raw: String): JsonObject = parseStrictProviderObject(raw) ?: malformed()

private fun JsonObject.requiredString(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: malformed()

private fun JsonObject.blockIndex(): Int =
    (this["contentBlockIndex"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 } ?: malformed()

private fun validateStop(body: JsonObject, hasTools: Boolean) {
    when (body.requiredString("stopReason")) {
        "end_turn", "tool_use", "stop_sequence" -> Unit
        "max_tokens" -> if (hasTools) malformed()
        else -> malformed()
    }
}
