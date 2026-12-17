package cc.noharry.agent.models.wire

import cc.noharry.agent.model.parseStrictProviderObject
import cc.noharry.agent.model.providerOptions
import cc.noharry.agent.models.MODELS_JSON
import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.models.encodePathSegment
import cc.noharry.agent.models.executeChecked
import cc.noharry.agent.models.httpFailureException
import cc.noharry.agent.models.httpOrigin
import cc.noharry.agent.models.isDnsLabel
import cc.noharry.agent.models.streamSsePayloads
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure-KMP wire client for Google Gemini (`google-generative-ai`) and Google Vertex AI (`google-vertex`).
 * Supports native `generateContent` / `streamGenerateContent?alt=sse`, multimodal inline images,
 * function declarations/calls/responses, thinking parts + `thoughtSignature` round-tripping, and cache usage.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
class GoogleGenerativeAiModelClient(
    private val model: String,
    private val baseUrl: String = DEFAULT_GEMINI_BASE_URL,
    private val auth: ModelAuth,
    private val stream: Boolean = true,
    private val maxOutputTokens: Int? = null,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val transport: HttpTransport = defaultAgentModelsHttpTransport(),
    private val isVertex: Boolean = false,
    private val reasoningEffort: String? = null,
) : ModelClient {
    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe()

    private val providerLabel = if (isVertex) "google-vertex" else "google-generative-ai"
    private val location = if (isVertex) validateVertexBaseUrl(baseUrl) else null

    override fun wireProfile(request: ModelRequest): String =
        "$providerLabel model=$model stream=$stream maxOutputTokens=${maxOutputTokens ?: "none"}" +
            (location?.let { " region=$it" } ?: "")

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val httpReq = buildHttpRequest(request)
        emit(ModelResponseMetadata(model = model))
        val state = ResponseState()
        if (stream) {
            streamSsePayloads(providerLabel, transport, httpReq).collect { payload ->
                if (payload.isNotBlank() && payload.trim() != "[DONE]") {
                    state.process(payload) { emit(it) }
                }
            }
        } else {
            val response = executeChecked(providerLabel, transport, httpReq)
            val json = try {
                response.body.decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                malformed()
            }
            state.process(json) { emit(it) }
        }
        state.finish().forEach { emit(it) }
        emit(ModelEvent.Completed)
    }

    internal fun buildHttpRequest(request: ModelRequest): HttpRequest {
        val action = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
        val cleanBase = baseUrl.trimEnd('/')
        val url = "$cleanBase/models/${encodePathSegment(model)}:$action"
        val headers = LinkedHashMap<String, String>(extraHeaders.size + 4)
        headers.putAll(extraHeaders)
        headers["Content-Type"] = "application/json"
        if (stream) headers["Accept"] = "text/event-stream"
        when (auth) {
            is ModelAuth.ApiKey -> headers["x-goog-api-key"] = auth.value
            is ModelAuth.Bearer -> headers["Authorization"] = "Bearer ${auth.token}"
            else -> Unit
        }
        return HttpRequest(method = "POST", url = url, headers = headers, body = encodeRequestBody(request).toString().encodeToByteArray())
    }

    internal fun encodeRequestBody(request: ModelRequest): JsonObject = buildJsonObject {
        val systemText = collectSystemText(request)
        if (systemText.isNotBlank()) {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", systemText) }) }
            }
        }
        put("contents", encodeContents(request.messages))
        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(buildJsonObject { put("functionDeclarations", encodeTools(request.tools)) })
            }
        }
        @OptIn(InternalAgentRuntimeApi::class)
        val effectiveEffort = request.reasoningEffort?.trim()?.takeIf { it.isNotEmpty() } ?: reasoningEffort
        @OptIn(InternalAgentRuntimeApi::class)
        val thinkingBudget = request.modelRef.providerOptions("google", model, effectiveEffort).thinkingBudgetTokens
        if (maxOutputTokens != null || thinkingBudget != null) {
            putJsonObject("generationConfig") {
                maxOutputTokens?.let { put("maxOutputTokens", it) }
                thinkingBudget?.let { budget ->
                    putJsonObject("thinkingConfig") { put("thinkingBudget", budget) }
                }
            }
        }
    }

    private fun collectSystemText(request: ModelRequest): String = buildList {
        request.system?.takeIf { it.isNotBlank() }?.let { add(it) }
        request.messages.filter { it.role == "system" && it.content.isNotBlank() }.forEach { add(it.content) }
    }.joinToString("\n\n")

    private fun encodeContents(messages: List<ModelMessage>): JsonArray = buildJsonArray {
        val callIdToName = mutableMapOf<String, String>()
        val nonSystem = messages.filter { it.role != "system" }
        var i = 0
        while (i < nonSystem.size) {
            val msg = nonSystem[i]
            when {
                msg.role == "assistant" -> {
                    val group = mutableListOf(msg)
                    while (i + 1 < nonSystem.size && nonSystem[i + 1].role == "assistant") group += nonSystem[++i]
                    add(encodeModelContent(group, callIdToName))
                }
                msg.role == "tool" -> {
                    val group = mutableListOf(msg)
                    while (i + 1 < nonSystem.size && nonSystem[i + 1].role == "tool") group += nonSystem[++i]
                    add(encodeToolResponsesContent(group, callIdToName))
                }
                else -> add(encodeUserContent(msg))
            }
            i++
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeUserContent(msg: ModelMessage): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("parts") {
            if (msg.content.isNotEmpty() || msg.images.isEmpty()) add(buildJsonObject { put("text", msg.content) })
            msg.images.forEach { img ->
                add(buildJsonObject {
                    putJsonObject("inlineData") {
                        put("mimeType", img.mediaType)
                        put("data", Base64.encode(img.bytes))
                    }
                })
            }
        }
    }

    private fun encodeModelContent(
        group: List<ModelMessage>,
        callIdToName: MutableMap<String, String>,
    ): JsonObject = buildJsonObject {
        put("role", "model")
        putJsonArray("parts") {
            group.forEach { msg ->
                val reasoning = msg.reasoningContent?.takeIf { it.isNotBlank() }
                val signature = msg.thinkingSignature?.takeIf { it.isNotBlank() }
                if (reasoning != null) {
                    add(buildJsonObject {
                        put("thought", true)
                        put("text", reasoning)
                        signature?.let { put("thoughtSignature", it) }
                    })
                }
                val isCall = !msg.toolCallId.isNullOrBlank() && !msg.toolName.isNullOrBlank()
                val visible = if (isCall) msg.assistantText else msg.assistantText.ifBlank { msg.content }
                if (visible.isNotEmpty()) {
                    add(buildJsonObject {
                        put("text", visible)
                        if (!isCall && reasoning == null) signature?.let { put("thoughtSignature", it) }
                    })
                }
                if (isCall) {
                    callIdToName[msg.toolCallId!!] = msg.toolName!!
                    val argsObj = runCatching { MODELS_JSON.parseToJsonElement(msg.toolArgumentsJson ?: "{}") as? JsonObject }.getOrNull()
                        ?: JsonObject(emptyMap())
                    add(buildJsonObject {
                        putJsonObject("functionCall") {
                            put("name", msg.toolName!!)
                            put("args", argsObj)
                        }
                        if (reasoning == null) signature?.let { put("thoughtSignature", it) }
                    })
                }
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeToolResponsesContent(
        group: List<ModelMessage>,
        callIdToName: Map<String, String>,
    ): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("parts") {
            group.forEach { msg ->
                val fnName = msg.toolCallId?.let { callIdToName[it] } ?: msg.toolName?.takeIf { it.isNotBlank() } ?: "tool"
                val parsedObj = runCatching { MODELS_JSON.parseToJsonElement(msg.content) as? JsonObject }.getOrNull()
                val responsePayload = parsedObj ?: buildJsonObject { put("result", msg.content) }
                add(buildJsonObject {
                    putJsonObject("functionResponse") {
                        put("name", fnName)
                        put("response", responsePayload)
                    }
                })
                msg.images.forEach { img ->
                    add(buildJsonObject {
                        putJsonObject("inlineData") {
                            put("mimeType", img.mediaType)
                            put("data", Base64.encode(img.bytes))
                        }
                    })
                }
            }
        }
    }

    private fun encodeTools(tools: List<ModelTool>): JsonArray = buildJsonArray {
        tools.forEach { tool ->
            val params = runCatching { MODELS_JSON.parseToJsonElement(tool.schemaJson) as? JsonObject }.getOrNull()
                ?: buildJsonObject { put("type", "object"); putJsonObject("properties") {} }
            add(buildJsonObject {
                put("name", tool.name)
                if (tool.description.isNotBlank()) put("description", tool.description)
                put("parameters", stripUnsupportedGeminiSchemaKeys(params))
            })
        }
    }

    private fun stripUnsupportedGeminiSchemaKeys(obj: JsonObject): JsonObject = buildJsonObject {
        obj.forEach { (k, v) ->
            if (k == "\$schema" || k == "additionalProperties") return@forEach
            val cleaned = when (v) {
                is JsonObject -> stripUnsupportedGeminiSchemaKeys(v)
                is JsonArray -> buildJsonArray {
                    v.forEach { el -> add(if (el is JsonObject) stripUnsupportedGeminiSchemaKeys(el) else el) }
                }
                else -> v
            }
            put(k, cleaned)
        }
    }

    private fun malformed(): Nothing = throw ModelClientException(
        RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, false, "$providerLabel returned a malformed response.",
    )

    @OptIn(InternalAgentRuntimeApi::class)
    private fun parsePayload(rawJson: String): JsonObject {
        val root = parseStrictProviderObject(rawJson) ?: malformed()
        val error = root["error"] ?: return root
        if (error !is JsonObject) malformed()
        val status = (error["status"] as? JsonPrimitive)?.contentOrNull
        val code = (error["code"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 400..599 } ?: when (status) {
            "UNAUTHENTICATED" -> 401
            "PERMISSION_DENIED" -> 403
            "RESOURCE_EXHAUSTED" -> 429
            "DEADLINE_EXCEEDED" -> 504
            "UNAVAILABLE", "INTERNAL" -> 500
            else -> 400
        }
        val message = (error["message"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        throw httpFailureException(providerLabel, code, message)
    }

    // Per collection. Omitted or repeated counters must not reset a previous cumulative snapshot.
    private inner class ResponseState {
        private var finished = false
        private var candidateIndex: Int? = null
        private var toolSeq = 0
        // Keep signatures and later deltas in wire order behind the first provisional call.
        private val pending = mutableListOf<ModelEvent>()
        private var prevInput = 0
        private var prevOutput = 0
        private var prevReasoning = 0
        private var prevCacheRead = 0

        suspend fun process(rawJson: String, emit: suspend (ModelEvent) -> Unit) {
            val root = parsePayload(rawJson)
            val candidates = root["candidates"]?.let { it as? JsonArray ?: malformed() }
            if (candidates.isNullOrEmpty()) {
                if (!stream || "usageMetadata" !in root) malformed()
            } else {
                // This client requests one candidate. Never combine actions from different alternatives.
                val candidate = candidates.singleOrNull() as? JsonObject ?: malformed()
                if (finished) malformed()
                processCandidate(candidate, emit)
            }
            root["usageMetadata"]?.let { usage -> emitUsage(usage as? JsonObject ?: malformed(), emit) }
        }

        private suspend fun processCandidate(candidate: JsonObject, emit: suspend (ModelEvent) -> Unit) {
            val index = candidate["index"]?.let {
                if (it !is JsonPrimitive || it.isString) malformed()
                it.content.toIntOrNull()?.takeIf { value -> value >= 0 } ?: malformed()
            } ?: 0
            if (candidateIndex != null && candidateIndex != index) malformed()
            candidateIndex = index
            val content = candidate["content"]?.let { it as? JsonObject ?: malformed() }
            val parts = content?.get("parts")?.let { it as? JsonArray ?: malformed() }
            if (!stream && parts.isNullOrEmpty()) malformed()
            parts?.forEach { part ->
                toolSeq = emitGeminiPart(part as? JsonObject ?: malformed(), toolSeq) { event ->
                    if (event is ModelEvent.ToolCall || pending.isNotEmpty()) pending += event else emit(event)
                }
            }
            val rawReason = candidate["finishReason"] ?: return
            val reason = (rawReason as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformed()
            when (reason) {
                "STOP" -> Unit
                "MAX_TOKENS" -> if (toolSeq != 0) malformed()
                "", "FINISH_REASON_UNSPECIFIED" -> missingFinish()
                else -> malformed()
            }
            finished = true
        }

        fun finish(): List<ModelEvent> {
            if (!finished) missingFinish()
            return pending
        }

        private fun missingFinish(): Nothing {
            if (!stream) malformed()
            throw ModelClientException(
                RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, true, "$providerLabel stream ended without finishReason.",
            )
        }

        private suspend fun emitUsage(usage: JsonObject, emit: suspend (ModelEvent) -> Unit) {
            fun increase(key: String, previous: Int): Int {
                val value = (usage[key] as? JsonPrimitive)?.intOrNull ?: return 0
                return if (value > previous) value - previous else 0
            }
            val delta = ModelEvent.UsageDelta(
                inputTokens = increase("promptTokenCount", prevInput),
                outputTokens = increase("candidatesTokenCount", prevOutput),
                reasoningTokens = increase("thoughtsTokenCount", prevReasoning),
                cacheReadTokens = increase("cachedContentTokenCount", prevCacheRead),
            )
            if (delta == ModelEvent.UsageDelta()) return
            prevInput += delta.inputTokens
            prevOutput += delta.outputTokens
            prevReasoning += delta.reasoningTokens
            prevCacheRead += delta.cacheReadTokens
            emit(delta)
        }
    }

    private suspend fun emitGeminiPart(
        part: JsonObject,
        seq: Int,
        emit: suspend (ModelEvent) -> Unit,
    ): Int {
        val sig = (part["thoughtSignature"] as? JsonPrimitive)?.contentOrNull
        val isThought = (part["thought"] as? JsonPrimitive)?.booleanOrNull == true
        val text = part["text"]?.let { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: malformed() }
        if (text == null && "functionCall" !in part && OTHER_PART_TYPES.none { part[it] is JsonObject }) malformed()
        if (isThought && (!text.isNullOrEmpty() || !sig.isNullOrBlank())) {
            emit(ModelEvent.ThinkingDelta(text = text.orEmpty(), signature = sig))
        } else if (!text.isNullOrEmpty()) {
            emit(ModelEvent.TextDelta(text))
        }
        val fnCall = part["functionCall"]?.let { it as? JsonObject ?: malformed() } ?: return seq
        val fnName = (fnCall["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: malformed()
        val nextSeq = seq + 1
        val callId = (fnCall["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "gemini_call_$nextSeq"
        val argsJson = fnCall["args"]?.let { (it as? JsonObject ?: malformed()).toString() } ?: "{}"
        if (!sig.isNullOrBlank() && !isThought) emit(ModelEvent.ThinkingDelta(text = "", signature = sig))
        emit(ModelEvent.ToolCall(id = callId, name = fnName, argumentsJson = argsJson))
        return nextSeq
    }

    companion object {
        private val OTHER_PART_TYPES = setOf("inlineData", "fileData", "functionResponse", "executableCode", "codeExecutionResult")
        const val DEFAULT_GEMINI_BASE_URL: String = "https://generativelanguage.googleapis.com/v1beta"

        /** Builds the canonical Google Vertex AI publisher base URL for [project] and [location]. */
        fun vertexBaseUrl(project: String, location: String): String {
            val cleanLoc = location.trim().lowercase()
            val cleanProj = project.trim()
            require(isDnsLabel(cleanProj) && isDnsLabel(cleanLoc)) { "Invalid Vertex AI project or location." }
            return "https://${vertexHost(cleanLoc)}/v1/projects/$cleanProj/locations/$cleanLoc/publishers/google"
        }

        private fun vertexHost(location: String): String =
            if (location == "global") "aiplatform.googleapis.com" else "$location-aiplatform.googleapis.com"

        internal fun validateVertexBaseUrl(url: String): String {
            val host = requireNotNull(httpOrigin(url)) { "Invalid Vertex AI URL." }.host
            require('?' !in url && '#' !in url) { "Vertex AI base URL must omit query and fragment." }
            val path = url.trimEnd('/').substringAfter("://").substringAfter('/', "").split('/')
            require(path.first() in setOf("v1", "v1beta1") && path.takeLast(2) == listOf("publishers", "google")) {
                "Vertex AI requires a versioned Google publisher URL."
            }
            val location = if (path.size == 3) "global" else {
                require(path.size == 7 && path[1] == "projects" && isDnsLabel(path[2]) &&
                    path[3] == "locations" && isDnsLabel(path[4])) { "Invalid Vertex AI project or location path." }
                path[4]
            }
            if (host.endsWith(".googleapis.com")) {
                require(host == vertexHost(location)) { "Vertex AI host does not match the publisher location." }
            }
            return location
        }
    }
}
