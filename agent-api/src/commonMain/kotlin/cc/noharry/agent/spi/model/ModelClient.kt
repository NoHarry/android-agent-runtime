package cc.noharry.agent.spi.model

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import kotlinx.coroutines.flow.Flow

interface ModelClient {
    /**
     * How many requests the runtime may send at once. The default,
     * [ProviderConcurrencyDeclaration.serialized], sends one at a time; a client that can take overlapping requests
     * declares [ProviderConcurrencyDeclaration.threadSafe] or [ProviderConcurrencyDeclaration.sessionFactory].
     */
        val providerConcurrency: ProviderConcurrencyDeclaration
        get() = ProviderConcurrencyDeclaration.serialized()

    /** Whether the selected model accepts images. A text-only client overrides this to reject image turns early. */
    fun supportsImageInput(model: ModelRef? = null): Boolean = true

    /**
     * The request as this client sends it. The runtime calls it before every request, logs what it returns and passes
     * that to [complete]. It changes only [ModelRequest.system], [ModelRequest.tools], [ModelRequest.toolChoice] and
     * [ModelRequest.promptCacheKey], and returns the same messages list; a request whose messages list is another one
     * fails its run. Deterministic, quick and safe to call from several threads. The default returns [request].
     */
    @ExperimentalAgentRuntimeApi
    fun prepare(request: ModelRequest): ModelRequest = request

    /**
     * What this client sends that [request] does not show, as one line that changes when it does: the model id it
     * sends, server-side tools it adds, its output limit, caching, streaming, and what it makes of the request's model
     * variant. The runtime logs it with the request's header, so a change of it is a logged change. The default, an empty
     * line, says the client sends nothing [request] does not show; a client whose configuration changes what it sends
     * returns that configuration, or the log cannot tell two such requests apart.
     */
    @ExperimentalAgentRuntimeApi
    fun wireProfile(request: ModelRequest): String = ""

    fun complete(request: ModelRequest): Flow<ModelEvent>
}

data class ModelRequest(
    val messages: List<ModelMessage>,
    val tools: List<ModelTool> = emptyList(),
    val system: String? = null,
    val modelRef: ModelRef? = null,
    /** Provider prompt-cache hint. */
    @property:ExperimentalAgentRuntimeApi
    val promptCacheKey: String? = null,
    /** Provider tool-selection hint. */
    @property:ExperimentalAgentRuntimeApi
    val toolChoice: String? = null,
    /** Explicit per-request reasoning effort (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`). */
    @property:ExperimentalAgentRuntimeApi
    val reasoningEffort: String? = null,
)

/** Provider/model/variant reference. */
data class ModelRef(
    val providerId: String,
    val modelId: String,
    val variant: String? = null,
) {
    /** Safe Java constructor for provider/model callers that omit a variant. */
    constructor(providerId: String, modelId: String) : this(
        providerId = providerId,
        modelId = modelId,
        variant = null,
    )
    fun normalized(): ModelRef =
        copy(
            providerId = providerId.trim(),
            modelId = modelId.trim(),
            variant = variant?.trim()?.takeIf { it.isNotEmpty() },
        )

    fun wireValue(): String {
        val normalized = normalized()
        return listOfNotNull(
            normalized.providerId.takeIf { it.isNotBlank() },
            normalized.modelId.takeIf { it.isNotBlank() },
            normalized.variant?.takeIf { it.isNotBlank() },
        ).joinToString(":")
    }
}

/** Model reasoning variant summary. */
data class ModelVariant(
    val id: String,
    val label: String,
)

data class ModelMessage(
    val role: String,
    val content: String,
    val images: List<ModelImage> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolArgumentsJson: String? = null,
    /**
     * Anthropic extended-thinking signature. When non-blank, the Anthropic
     * serializer emits a `thinking` content block (using [reasoningContent] as the
     * thinking text) alongside any `tool_use` block. This is required by
     * Anthropic's thinking-mode contract: thinking blocks must be passed back
     * verbatim in subsequent turns. OpenAI serialization ignores this field.
     */
    val thinkingSignature: String? = null,
    /**
     * Backend tools this message loads into the conversation, for providers with mid-conversation tool changes
     * (DeepSeek's `tool_addition`): a tool sent [ModelTool.deferred] becomes callable from here on, and the request's
     * tool list need not change. A message carrying them is a system update.
     */
    @property:ExperimentalAgentRuntimeApi
    val toolAdditions: List<String> = emptyList(),
    /**
     * What the model said to the user in the round that made this tool call ("帮你调高一点。"), kept on the round's
     * first call so the next request shows the model its own words. Empty on
     * other messages.
     */
    @property:ExperimentalAgentRuntimeApi
    val assistantText: String = "",
    /**
     * The assistant's reasoning, separate from user-visible [content]. Clients replay it only when their provider
     * supports reasoning history; [thinkingSignature] authenticates it for providers that sign thinking blocks.
     */
    val reasoningContent: String? = null,
)

/** Bounded image attachment for provider multimodal requests. */
data class ModelImage(
    val bytes: ByteArray,
    val mediaType: String,
    val sourcePath: String,
    val detail: String = IMAGE_DETAIL_AUTO,
    val sha256: String = defaultImageSha256(bytes),
) {
    init {
        require(mediaType in ALLOWED_IMAGE_MEDIA_TYPES) { "Unsupported image media type: $mediaType" }
        require(bytes.isNotEmpty()) { "Image bytes must not be empty." }
        require(bytes.size <= MAX_MODEL_IMAGE_BYTES) { "Image exceeds max bytes: $sourcePath" }
        require(detail in ALLOWED_IMAGE_DETAIL_VALUES) { "Unsupported image detail: $detail" }
        require(isLowercaseSha256Hex(sha256)) { "Image sha256 must be 64 lowercase hex characters: $sha256" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ModelImage) return false
        return sha256 == other.sha256 &&
            mediaType == other.mediaType &&
            sourcePath == other.sourcePath &&
            detail == other.detail
    }

    override fun hashCode(): Int {
        var result = sha256.hashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + sourcePath.hashCode()
        result = 31 * result + detail.hashCode()
        return result
    }

    override fun toString(): String =
        "ModelImage(sha256=$sha256, mediaType=$mediaType, byteCount=${bytes.size}, sourcePath=$sourcePath, detail=$detail)"
}

/** Compact content-addressed fingerprint of a [ModelImage] without holding raw image bytes. */
data class ModelImageFingerprint(
    val sha256: String,
    val mediaType: String,
    val byteCount: Int,
    val sourcePath: String? = null,
    val detail: String = IMAGE_DETAIL_AUTO,
) {
    init {
        require(isLowercaseSha256Hex(sha256)) { "Image sha256 must be 64 lowercase hex characters: $sha256" }
        require(mediaType.isNotBlank()) { "Image mediaType must not be blank." }
        require(byteCount >= 0) { "Image byteCount must not be negative: $byteCount" }
        require(detail.isNotBlank()) { "Image detail must not be blank." }
    }
}

/** Returns a compact byte-free fingerprint for this image. */
fun ModelImage.fingerprint(): ModelImageFingerprint =
    ModelImageFingerprint(
        sha256 = sha256,
        mediaType = mediaType,
        byteCount = bytes.size,
        sourcePath = sourcePath,
        detail = detail,
    )

data class ModelTool(
    val name: String,
    val schemaJson: String,
    /**
     * Declared but not loaded (`defer_loading`): it costs no input and cannot be called until a message's
     * [ModelMessage.toolAdditions] names it.
     */
    @property:ExperimentalAgentRuntimeApi
    val deferred: Boolean = false,
    /** What the tool does, sent with its definition; native tools keep theirs in the schema. */
    @property:ExperimentalAgentRuntimeApi
    val description: String = "",
)

sealed interface ModelEvent {
    data class ThinkingDelta(
        val text: String,
        /** Anthropic extended-thinking signature; null for non-Anthropic providers. */
        val signature: String? = null,
    ) : ModelEvent

    data class TextDelta(val text: String) : ModelEvent

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
    ) : ModelEvent

    data class UsageDelta(
        val inputTokens: Int = 0,
        val outputTokens: Int = 0,
        val reasoningTokens: Int = 0,
        val cacheReadTokens: Int = 0,
        val cacheWriteTokens: Int = 0,
    ) : ModelEvent

    data class SearchActivity(
        val provider: String,
        val queryPreview: String = "",
        val resultCount: Int? = null,
    ) : ModelEvent

    data object Completed : ModelEvent
}

/** Provider response metadata event. Public so implementation modules can emit it. */
data class ModelResponseMetadata(
    val model: String = "",
    val systemFingerprint: String = "",
) : ModelEvent

internal const val MAX_MODEL_IMAGE_BYTES = 4 * 1024 * 1024
internal const val IMAGE_DETAIL_AUTO = "auto"
internal val ALLOWED_IMAGE_MEDIA_TYPES = setOf("image/png", "image/jpeg", "image/webp")
internal val ALLOWED_IMAGE_DETAIL_VALUES = setOf("low", "high", IMAGE_DETAIL_AUTO)

@OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
private fun defaultImageSha256(bytes: ByteArray): String =
    if (bytes.size in 1..MAX_MODEL_IMAGE_BYTES) sha256Hex(bytes) else ""
