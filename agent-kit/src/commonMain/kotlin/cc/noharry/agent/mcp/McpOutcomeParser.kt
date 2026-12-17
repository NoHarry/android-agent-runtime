package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.interaction.McpInputMode
import cc.noharry.agent.mcp.interaction.McpInputRequest
import cc.noharry.agent.mcp.interaction.McpMrtrElicitationSession
import cc.noharry.agent.mcp.interaction.extractMrtrInputRequests
import cc.noharry.agent.mcp.interaction.extractOpaqueRequestState
import cc.noharry.agent.kit.internal.KitSha256
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.model.ModelImage
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val MAX_MCP_IMAGE_BYTES = 4 * 1024 * 1024
private const val MAX_MCP_IMAGE_BASE64_CHARS = 6_000_000
private val ALLOWED_MCP_IMAGE_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp")
private const val READ_ONLY_EFFECT = "READ_ONLY"
private const val MUTATING_EFFECT = "MUTATING"
private const val UNKNOWN_EFFECT = "UNKNOWN"
private const val EMPTY_SCHEMA_JSON = """{"type":"object","additionalProperties":true}"""

internal enum class JsonRpcEnvelopeValidationError(val message: String) {
    INVALID_JSONRPC_VERSION("JSON-RPC response must declare jsonrpc == \"2.0\"."),
    ID_MISMATCH("JSON-RPC response id did not match request id."),
    MISSING_RESULT_AND_ERROR("JSON-RPC response must contain either 'result' or 'error'."),
    BOTH_RESULT_AND_ERROR("JSON-RPC response must not contain both 'result' and 'error'."),
    INVALID_ERROR_OBJECT("JSON-RPC response 'error' field must be a JSON object."),
}

/**
 * Strictly validates a JSON-RPC 2.0 response envelope for BOTH buffered JSON and SSE frames:
 * - `jsonrpc == "2.0"`
 * - `result` XOR `error` (never neither, never both; `error` must be a [JsonObject])
 * - `id` equals [expectedId] when [expectedId] is non-null (optionally allowing null `id` on error frames)
 */
internal fun validateJsonRpcResponseEnvelope(
    envelope: JsonObject,
    expectedId: JsonElement?,
    allowNullIdOnError: Boolean = false,
): JsonRpcEnvelopeValidationError? {
    if (envelope.stringField("jsonrpc") != "2.0") {
        return JsonRpcEnvelopeValidationError.INVALID_JSONRPC_VERSION
    }
    validateResponsePayload(envelope)?.let { return it }
    val actualId = envelope["id"]
    if (allowNullIdOnError && "error" in envelope && actualId is JsonNull) return null
    if (actualId !is JsonPrimitive || (!actualId.isString && actualId.longOrNull == null) ||
        (expectedId != null && actualId != expectedId)
    ) return JsonRpcEnvelopeValidationError.ID_MISMATCH
    return null
}

private fun validateResponsePayload(envelope: JsonObject): JsonRpcEnvelopeValidationError? {
    val hasResult = "result" in envelope
    val error = envelope["error"]
    return when {
        hasResult && error != null -> JsonRpcEnvelopeValidationError.BOTH_RESULT_AND_ERROR
        !hasResult && error == null -> JsonRpcEnvelopeValidationError.MISSING_RESULT_AND_ERROR
        error != null && error !is JsonObject -> JsonRpcEnvelopeValidationError.INVALID_ERROR_OBJECT
        else -> null
    }
}

/** Classifies JSON-RPC 2.0 responses, including MCP task acceptance and input requests. */
object McpJsonRpcClassifier {
    /** Use the original wire text to reject invalid literals and repeated object keys at any depth. */
    fun classifyRawResponse(
        rawJson: String,
        expectedId: JsonElement? = null,
        allowNullIdOnError: Boolean = false,
        validateToolCallResult: Boolean = false,
        ambiguousFailureIsUnknown: Boolean = false,
    ): McpCallOutcome {
        val envelope = parseJsonObjectOrNull(rawJson)
            ?: return malformed("Invalid JSON-RPC response object.", ambiguousFailureIsUnknown)
        return classifyResponse(envelope, expectedId, allowNullIdOnError, validateToolCallResult, ambiguousFailureIsUnknown)
    }

    private fun malformed(message: String, ambiguous: Boolean): McpCallOutcome =
        if (ambiguous) McpCallOutcome.UnknownOutcome(message, causeMessage = message)
        else McpCallOutcome.TransportFailure(message, retryable = false)

    /**
     * Set [validateToolCallResult] for `tools/call`. After non-idempotent dispatch, set
     * [ambiguousFailureIsUnknown] to keep malformed replies from authorizing a retry.
     */
    fun classifyResponse(
        envelope: JsonObject,
        expectedId: JsonElement? = null,
        allowNullIdOnError: Boolean = false,
        validateToolCallResult: Boolean = false,
        ambiguousFailureIsUnknown: Boolean = false,
    ): McpCallOutcome = classifyPayload(
        envelope, validateToolCallResult, ambiguousFailureIsUnknown,
        validateJsonRpcResponseEnvelope(envelope, expectedId, allowNullIdOnError),
    )

    // Legacy clients may strip the wire headers after handling correlation themselves.
    internal fun classifyLegacyPayload(envelope: JsonObject, method: String, idempotent: Boolean): McpCallOutcome =
        if ("jsonrpc" in envelope || "id" in envelope) classifyMcpResponse(envelope, method, idempotent)
        else classifyPayload(envelope, method == McpMethods.TOOLS_CALL, !idempotent, validateResponsePayload(envelope))

    private fun classifyPayload(
        envelope: JsonObject,
        validateToolCallResult: Boolean,
        ambiguousFailureIsUnknown: Boolean,
        validationError: JsonRpcEnvelopeValidationError?,
    ): McpCallOutcome {
        validationError?.let { return malformed(it.message, ambiguousFailureIsUnknown) }
        val error = envelope["error"] as? JsonObject
        if (error != null) {
            val code = (error["code"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            val message = error.stringField("message")
            if (code == null || message == null) return malformed("Invalid JSON-RPC error code or message.", ambiguousFailureIsUnknown)
            return McpCallOutcome.RpcFailure(code, message, error["data"]?.takeUnless { it is JsonNull })
        }
        val result = envelope.getValue("result")
        val obj = result as? JsonObject
        if (obj != null) {
            parseInputRequiredOutcome(obj)?.let { return it }
            parseTaskAcceptedOutcome(obj)?.let { return it }
        }
        if (validateToolCallResult && (obj == null || !validToolResult(obj))) {
            return malformed("Invalid MCP tools/call result.", ambiguousFailureIsUnknown)
        }
        val meta = (obj?.get("_meta") as? JsonObject) ?: (envelope["_meta"] as? JsonObject)
        return McpCallOutcome.Complete(result, meta)
    }

    private fun validToolResult(result: JsonObject): Boolean {
        if ("task" in result || result.stringField("resultType")?.lowercase() in setOf("task", "task_accepted")) return false
        val error = result["isError"]
        if (error != null &&
            (error !is JsonPrimitive || error.isString || error.content !in setOf("true", "false"))
        ) return false
        val content = result["content"]
        if (content != null) {
            if (content !is JsonArray) return false
            if (content.any { it !is JsonObject || !validContentBlock(it) }) return false
        }
        val structured = result["structuredContent"]
        if (structured != null && structured !is JsonNull && structured !is JsonObject) return false
        return content is JsonArray || structured is JsonObject
    }

    private fun validContentBlock(block: JsonObject): Boolean = when (val type = block.stringField("type")) {
        "text" -> block.stringField("text") != null
        "image", "audio" -> block.stringField("data") != null && block.stringField("mimeType") != null
        "resource" -> (block["resource"] as? JsonObject)?.stringField("uri") != null
        "resource_link" -> block.stringField("uri") != null
        else -> !type.isNullOrBlank() // Extension blocks retain their own schema.
    }
}

internal fun classifyMcpResponse(envelope: JsonObject, method: String, idempotent: Boolean): McpCallOutcome =
    McpJsonRpcClassifier.classifyResponse(
        envelope,
        validateToolCallResult = method == McpMethods.TOOLS_CALL,
        ambiguousFailureIsUnknown = !idempotent,
    )

internal fun parseInputRequiredOutcome(result: JsonObject): McpCallOutcome.InputRequired? {
    val resultType = result.stringField("resultType")?.lowercase()
    if (resultType != "input_required") return null
    val requestState = extractOpaqueRequestState(result)
    val keyedRequests = extractMrtrInputRequests(result, requestState)
        ?.takeIf { it.isNotEmpty() }
        ?: run {
            val fallbackObj = (result["elicitation"] as? JsonObject)
                ?: (result["prompt"] as? JsonObject)
                ?: result
            val stateText = (requestState as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: requestState?.toString()
            mapOf(McpMrtrElicitationSession.DEFAULT_INPUT_KEY to parseInputRequest(fallbackObj, stateText))
        }
    return McpCallOutcome.InputRequired(
        requestState = requestState,
        inputRequests = keyedRequests,
        raw = result,
    )
}

internal fun parseInputRequest(source: JsonObject, requestState: String? = null): McpInputRequest {
    val url = source.stringField("url")
    val rawMode = source.stringField("mode")?.lowercase()
    val mode = when {
        rawMode == "url" -> McpInputMode.URL
        rawMode == "form" -> McpInputMode.FORM
        !url.isNullOrBlank() -> McpInputMode.URL
        else -> McpInputMode.FORM
    }
    return McpInputRequest(
        mode = mode,
        message = source.stringField("message").orEmpty(),
        requestedSchema = source["requestedSchema"] as? JsonObject,
        url = url,
        elicitationId = source.stringField("elicitationId"),
        requestState = requestState ?: source.stringField("requestState"),
        raw = source,
    )
}

internal fun parseTaskAcceptedOutcome(result: JsonObject): McpCallOutcome.TaskAccepted? {
    val resultType = result.stringField("resultType")?.lowercase()
    val taskObj = result["task"] as? JsonObject
    val isExplicitTaskType = resultType == "task_accepted" || resultType == "task"
    val taskId = taskObj?.stringField("taskId") ?: result.stringField("taskId")
    if (taskId.isNullOrBlank()) return null
    if (taskObj == null && !isExplicitTaskType) {
        val status = result.stringField("status")?.lowercase() ?: return null
        if (status !in TASK_ACCEPTANCE_STATUSES) return null
    }
    val status = taskObj?.stringField("status") ?: result.stringField("status") ?: "working"
    val pollAfter = taskObj?.longField("pollInterval")
        ?: taskObj?.longField("pollAfterMs")
        ?: result.longField("pollInterval")
        ?: result.longField("pollAfterMs")
    return McpCallOutcome.TaskAccepted(
        taskId = taskId,
        status = status,
        pollAfterMs = pollAfter,
        raw = result,
    )
}

/**
 * Parses an MCP `tools/call` result, extracting valid images (<= 4 MiB, png/jpeg/webp) into [ModelImage]
 * with SHA-256 digests, stripping Base64 blobs from `sanitizedResultJson`, and preserving `resource_link`
 * blocks and arbitrary JSON (`JsonElement`) `structuredContent`.
 */
fun parseMcpToolCallOutput(
    result: JsonElement,
    meta: JsonObject? = null,
    serverId: String = "mcp",
    toolName: String = "tool",
): McpToolCallOutput {
    val obj = result as? JsonObject ?: return McpToolCallOutput(
        isError = false,
        content = emptyList(),
        images = emptyList(),
        structuredContent = result,
        sanitizedResultJson = result.toString(),
        meta = meta,
    )
    val isError = obj.booleanField("isError") == true
    val structuredContent = obj["structuredContent"]
    val rawContent = (obj["content"] as? JsonArray).orEmpty()
    val parsedBlocks = mutableListOf<McpContentBlock>()
    val extractedImages = mutableListOf<ModelImage>()
    val sanitizedContent = buildJsonArray {
        rawContent.forEachIndexed { index, element ->
            val (block, sanitizedElement) = parseAndSanitizeContentItem(element, serverId, toolName, index, extractedImages)
            parsedBlocks += block
            add(sanitizedElement)
        }
    }
    val sanitizedObj = buildJsonObject {
        obj.forEach { (key, value) ->
            if (key == "content") put("content", sanitizedContent) else put(key, value)
        }
    }
    return McpToolCallOutput(
        isError = isError,
        content = parsedBlocks,
        images = extractedImages,
        structuredContent = structuredContent,
        sanitizedResultJson = sanitizedObj.toString(),
        meta = meta ?: (obj["_meta"] as? JsonObject),
    )
}

private fun parseAndSanitizeContentItem(
    element: JsonElement,
    serverId: String,
    toolName: String,
    index: Int,
    imagesOut: MutableList<ModelImage>,
): Pair<McpContentBlock, JsonElement> {
    val obj = element as? JsonObject ?: return McpContentBlock.Unknown("non_object", JsonObject(emptyMap())) to element
    return when (val type = obj.stringField("type").orEmpty()) {
        "text" -> McpContentBlock.Text(obj.stringField("text").orEmpty()) to obj
        "image" -> parseImageContentBlock(obj, serverId, toolName, index, imagesOut)
        "resource_link" -> parseResourceLinkBlock(obj) to obj
        "resource" -> parseEmbeddedResourceBlock(obj) to obj
        else -> McpContentBlock.Unknown(type, obj) to obj
    }
}

private fun parseImageContentBlock(
    obj: JsonObject,
    serverId: String,
    toolName: String,
    index: Int,
    imagesOut: MutableList<ModelImage>,
): Pair<McpContentBlock.Image, JsonObject> {
    val mimeType = normalizeMimeType(obj.stringField("mimeType").orEmpty())
    val data = obj.stringField("data").orEmpty()
    val decoded = decodeBoundedImage(mimeType, data)
    val sourcePath = "mcp://$serverId/$toolName/image-$index"
    if (decoded.bytes != null) {
        val sha256 = KitSha256.hex(decoded.bytes)
        val modelImage = ModelImage(
            bytes = decoded.bytes,
            mediaType = mimeType,
            sourcePath = sourcePath,
            sha256 = sha256,
        )
        imagesOut += modelImage
        val placeholder = buildImagePlaceholder(obj, mimeType, decoded.bytes.size, sha256, null)
        return McpContentBlock.Image(mimeType = mimeType, image = modelImage) to placeholder
    }
    val placeholder = buildImagePlaceholder(obj, mimeType, null, null, decoded.rejectedReason)
    return McpContentBlock.Image(mimeType = mimeType, image = null, rejectedReason = decoded.rejectedReason) to placeholder
}

private data class DecodedImageBytes(val bytes: ByteArray? = null, val rejectedReason: String? = null)

@OptIn(ExperimentalEncodingApi::class)
private fun decodeBoundedImage(mimeType: String, base64Data: String): DecodedImageBytes {
    if (mimeType !in ALLOWED_MCP_IMAGE_MIME_TYPES) return DecodedImageBytes(rejectedReason = "unsupported_media_type")
    if (base64Data.isBlank()) return DecodedImageBytes(rejectedReason = "empty_image")
    if (base64Data.length > MAX_MCP_IMAGE_BASE64_CHARS) return DecodedImageBytes(rejectedReason = "exceeds_4mib_limit")
    val compact = stripAsciiWhitespace(base64Data)
    val estimatedBytes = (compact.length.toLong() * 3L) / 4L
    if (estimatedBytes > MAX_MCP_IMAGE_BYTES + 4L) return DecodedImageBytes(rejectedReason = "exceeds_4mib_limit")
    val bytes = try {
        Base64.decode(compact)
    } catch (_: IllegalArgumentException) {
        return DecodedImageBytes(rejectedReason = "invalid_base64")
    }
    if (bytes.isEmpty()) return DecodedImageBytes(rejectedReason = "empty_image")
    if (bytes.size > MAX_MCP_IMAGE_BYTES) return DecodedImageBytes(rejectedReason = "exceeds_4mib_limit")
    return DecodedImageBytes(bytes = bytes)
}

private fun buildImagePlaceholder(
    original: JsonObject,
    mimeType: String,
    byteCount: Int?,
    sha256: String?,
    rejectedReason: String?,
): JsonObject = buildJsonObject {
    put("type", "image")
    put("mimeType", mimeType)
    put("omittedBase64", true)
    byteCount?.let { put("byteCount", it) }
    sha256?.let { put("sha256", it) }
    rejectedReason?.let { put("rejectedReason", it) }
    original["annotations"]?.let { put("annotations", it) }
}

private fun parseResourceLinkBlock(obj: JsonObject): McpContentBlock.ResourceLink =
    McpContentBlock.ResourceLink(
        uri = obj.stringField("uri").orEmpty(),
        name = obj.stringField("name"),
        title = obj.stringField("title"),
        description = obj.stringField("description"),
        mimeType = obj.stringField("mimeType"),
        size = obj.longField("size"),
        annotations = obj["annotations"] as? JsonObject,
    )

private fun parseEmbeddedResourceBlock(obj: JsonObject): McpContentBlock {
    val resource = obj["resource"] as? JsonObject ?: return McpContentBlock.Unknown("resource", obj)
    val content = parseResourceContentItem(resource) ?: return McpContentBlock.Unknown("resource", obj)
    return McpContentBlock.EmbeddedResource(content)
}

internal fun parseToolDescriptor(element: JsonElement): ToolDescriptor? {
    val item = element as? JsonObject ?: return null
    val name = item.stringField("name") ?: return null
    val annotations = (item["annotations"] as? JsonObject)?.let(::parseToolAnnotations)
    val effectKind = when {
        annotations?.destructiveHint == true -> MUTATING_EFFECT
        annotations?.readOnlyHint == false -> MUTATING_EFFECT
        annotations?.readOnlyHint == true -> READ_ONLY_EFFECT
        else -> UNKNOWN_EFFECT
    }
    return ToolDescriptor(
        name = name,
        description = item.stringField("description").orEmpty(),
        inputSchemaJson = (item["inputSchema"] as? JsonObject)?.toString() ?: EMPTY_SCHEMA_JSON,
        title = item.stringField("title") ?: annotations?.title ?: item.stringField("description") ?: name,
        effectKind = effectKind,
        outputSchemaJson = (item["outputSchema"] as? JsonObject)?.toString(),
        annotations = annotations,
    )
}

internal fun parseToolAnnotations(obj: JsonObject): ToolAnnotations =
    ToolAnnotations(
        title = obj.stringField("title"),
        readOnlyHint = obj.booleanField("readOnlyHint"),
        destructiveHint = obj.booleanField("destructiveHint"),
        idempotentHint = obj.booleanField("idempotentHint"),
        openWorldHint = obj.booleanField("openWorldHint"),
    )

internal fun parseServerDiscovery(result: JsonObject, fallbackVersion: String): McpServerDiscovery {
    val serverInfoObj = result["serverInfo"] as? JsonObject
    val info = serverInfoObj?.stringField("name")?.let { name ->
        McpServerInfo(
            name = name,
            version = serverInfoObj.stringField("version").orEmpty(),
            title = serverInfoObj.stringField("title"),
        )
    }
    val supported = extractStringArray(result["supportedProtocolVersions"])
        .ifEmpty { extractStringArray(result["supportedVersions"]) }
    return McpServerDiscovery(
        protocolVersion = result.stringField("protocolVersion") ?: fallbackVersion,
        serverInfo = info,
        capabilities = (result["capabilities"] as? JsonObject) ?: JsonObject(emptyMap()),
        instructions = result.stringField("instructions"),
        supportedProtocolVersions = supported,
        raw = result,
    )
}

internal fun parseResourceDescriptor(element: JsonElement): McpResourceDescriptor? {
    val item = element as? JsonObject ?: return null
    val uri = item.stringField("uri")?.takeIf(String::isNotBlank) ?: return null
    return McpResourceDescriptor(
        uri = uri,
        name = item.stringField("name").orEmpty(),
        title = item.stringField("title"),
        description = item.stringField("description"),
        mimeType = item.stringField("mimeType"),
        size = item.longField("size"),
        annotations = item["annotations"] as? JsonObject,
    )
}

internal fun parseResourceTemplateDescriptor(element: JsonElement): McpResourceTemplateDescriptor? {
    val item = element as? JsonObject ?: return null
    val uriTemplate = item.stringField("uriTemplate")?.takeIf(String::isNotBlank) ?: return null
    return McpResourceTemplateDescriptor(
        uriTemplate = uriTemplate,
        name = item.stringField("name").orEmpty(),
        title = item.stringField("title"),
        description = item.stringField("description"),
        mimeType = item.stringField("mimeType"),
        annotations = item["annotations"] as? JsonObject,
    )
}

internal fun parseResourceReadResult(result: JsonObject): McpResourceReadResult {
    val contents = (result["contents"] as? JsonArray).orEmpty().mapNotNull { item ->
        (item as? JsonObject)?.let(::parseResourceContentItem)
    }
    return McpResourceReadResult(contents = contents, raw = result)
}

internal fun parseResourceContentItem(obj: JsonObject): McpResourceContent? {
    val uri = obj.stringField("uri") ?: return null
    val mimeType = obj.stringField("mimeType")
    obj.stringField("text")?.let { return McpResourceContent.Text(uri = uri, text = it, mimeType = mimeType) }
    obj.stringField("blob")?.let { return McpResourceContent.Blob(uri = uri, blobBase64 = it, mimeType = mimeType) }
    return null
}

internal fun parsePromptDescriptor(element: JsonElement): McpPromptDescriptor? {
    val item = element as? JsonObject ?: return null
    val name = item.stringField("name")?.takeIf(String::isNotBlank) ?: return null
    val args = (item["arguments"] as? JsonArray).orEmpty().mapNotNull { argEl ->
        val arg = argEl as? JsonObject ?: return@mapNotNull null
        val argName = arg.stringField("name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        McpPromptArgument(
            name = argName,
            description = arg.stringField("description"),
            required = arg.booleanField("required") == true,
        )
    }
    return McpPromptDescriptor(
        name = name,
        title = item.stringField("title"),
        description = item.stringField("description"),
        arguments = args,
    )
}

internal fun parsePromptGetResult(result: JsonObject, serverId: String = "mcp", promptName: String = "prompt"): McpPromptGetResult {
    val messages = (result["messages"] as? JsonArray).orEmpty().mapIndexedNotNull { index, msgEl ->
        val msg = msgEl as? JsonObject ?: return@mapIndexedNotNull null
        val role = msg.stringField("role") ?: "user"
        val contentEl = msg["content"] ?: return@mapIndexedNotNull null
        val images = mutableListOf<ModelImage>()
        val (block, _) = parseAndSanitizeContentItem(contentEl, serverId, promptName, index, images)
        McpPromptMessage(role = role, content = block, raw = msg)
    }
    return McpPromptGetResult(
        description = result.stringField("description"),
        messages = messages,
        raw = result,
    )
}

internal fun parseServerNotification(envelope: JsonObject): McpServerNotification? {
    val method = envelope.stringField("method") ?: return null
    if (envelope["id"] != null && envelope["id"] !is JsonNull) return null
    val params = (envelope["params"] as? JsonObject) ?: JsonObject(emptyMap())
    return when (method) {
        McpMethods.NOTIFICATIONS_SUBSCRIPTIONS_ACKNOWLEDGED -> McpServerNotification.SubscriptionsAcknowledged(
            subscriptionId = params.stringField("subscriptionId") ?: params.stringField("id"),
            channels = extractStringArray(params["channels"])
                .ifEmpty { extractStringArray(params["subscriptions"]) },
            params = params,
        )
        McpMethods.NOTIFICATIONS_TOOLS_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.TOOLS, params)
        McpMethods.NOTIFICATIONS_RESOURCES_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.RESOURCES, params)
        McpMethods.NOTIFICATIONS_PROMPTS_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.PROMPTS, params)
        McpMethods.NOTIFICATIONS_RESOURCES_UPDATED -> McpServerNotification.ResourceUpdated(
            uri = params.stringField("uri").orEmpty(),
            params = params,
        )
        McpMethods.NOTIFICATIONS_PROGRESS -> McpServerNotification.Progress(
            progressToken = params["progressToken"],
            progress = (params["progress"] as? JsonPrimitive)?.doubleOrNull,
            total = (params["total"] as? JsonPrimitive)?.doubleOrNull,
            message = params.stringField("message"),
            params = params,
        )
        else -> McpServerNotification.Custom(method = method, params = params)
    }
}

internal fun extractStringArray(element: JsonElement?): List<String> =
    (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }

internal fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.booleanField(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.intField(name: String): Int? =
    (this[name] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.longField(name: String): Long? =
    (this[name] as? JsonPrimitive)?.longOrNull

private fun normalizeMimeType(raw: String): String =
    raw.substringBefore(';').trim().lowercase()

private fun stripAsciiWhitespace(input: String): String {
    if (input.none { it == '\n' || it == '\r' || it == ' ' || it == '\t' }) return input
    val out = StringBuilder(input.length)
    for (ch in input) {
        if (ch != '\n' && ch != '\r' && ch != ' ' && ch != '\t') out.append(ch)
    }
    return out.toString()
}

private val TASK_ACCEPTANCE_STATUSES = setOf("working", "running", "pending", "accepted", "input_required")
