package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import java.security.MessageDigest

/**
 * Where a model request first differs from the previous request of its session. A provider caches a prompt by its
 * prefix, so the first part that changed is where the cache stops; a change in the system prompt or the tool list at
 * the start of a run means the run pays for most of its input again. Keeps compact immutable fingerprints (never
 * retaining raw [ModelMessage] or [ModelImage] byte arrays) across recent model clients.
 */
internal object PromptPrefix {
    private val previous = LinkedHashMap<String, PromptShape>(16, 0.75f, true)

    @OptIn(ExperimentalAgentRuntimeApi::class)
    fun compare(request: ModelRequest): String {
        val current = fingerprint(request)
        val before = remember(request.promptCacheKey.orEmpty(), current) ?: return "first request of this session"
        val system = commonBytePrefix(before.system, current.system)
        val tools = commonPrefix(before.tools, current.tools)
        val messages = commonPrefix(before.messages, current.messages)
        val change = when {
            system < current.system.size || system < before.system.size -> "system"
            tools < current.tools.size || tools < before.tools.size -> "tools"
            messages < before.messages.size -> "messages"
            else -> "none (only appended)"
        }
        return "system same $system/${current.system.size}B · tools same $tools/${current.tools.size} · " +
            "messages same $messages/${current.messages.size} · first change: $change"
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    internal fun fingerprint(request: ModelRequest): PromptShape = PromptShape(
        system = request.system.orEmpty().toByteArray(Charsets.UTF_8),
        tools = request.tools.map(::toolFingerprint),
        messages = request.messages.map(::messageFingerprint),
    )

    internal fun remembered(key: String): PromptShape? = synchronized(previous) { previous[key] }

    private fun remember(key: String, shape: PromptShape): PromptShape? = synchronized(previous) {
        val before = previous.put(key, shape)
        if (previous.size > MAX_RECENT_PROMPTS) previous.remove(previous.keys.first())
        before
    }

    private const val MAX_RECENT_PROMPTS = 16
}

internal class PromptShape(
    val system: ByteArray,
    val tools: List<ToolFingerprint>,
    val messages: List<MessageFingerprint>,
)

internal data class ToolFingerprint(
    val name: String,
    val schemaSha256: String,
    val descriptionSha256: String,
    val deferred: Boolean,
)

internal data class ImageFingerprint(
    val sha256: String,
    val byteSize: Int,
    val mediaType: String,
    val sourcePath: String,
    val detail: String,
)

internal data class MessageFingerprint(
    val role: String,
    val contentSha256: String,
    val contentLength: Int,
    val images: List<ImageFingerprint>,
    val toolCallId: String?,
    val toolName: String?,
    val toolArgumentsSha256: String?,
    val thinkingSignatureSha256: String?,
    val toolAdditions: List<String>,
    val assistantTextSha256: String,
    val reasoningSha256: String?,
)

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun toolFingerprint(tool: ModelTool): ToolFingerprint = ToolFingerprint(
    name = tool.name,
    schemaSha256 = sha256Hex(tool.schemaJson),
    descriptionSha256 = sha256Hex(tool.description),
    deferred = tool.deferred,
)

private fun imageFingerprint(image: ModelImage): ImageFingerprint = ImageFingerprint(
    sha256 = sha256Hex(image.bytes),
    byteSize = image.bytes.size,
    mediaType = image.mediaType,
    sourcePath = image.sourcePath,
    detail = image.detail,
)

@OptIn(ExperimentalAgentRuntimeApi::class)
private fun messageFingerprint(message: ModelMessage): MessageFingerprint = MessageFingerprint(
    role = message.role,
    contentSha256 = sha256Hex(message.content),
    contentLength = message.content.length,
    images = message.images.map(::imageFingerprint),
    toolCallId = message.toolCallId,
    toolName = message.toolName,
    toolArgumentsSha256 = message.toolArgumentsJson?.let(::sha256Hex),
    thinkingSignatureSha256 = message.thinkingSignature?.let(::sha256Hex),
    toolAdditions = message.toolAdditions.toList(),
    assistantTextSha256 = sha256Hex(message.assistantText),
    reasoningSha256 = message.reasoningContent?.let(::sha256Hex),
)

private fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val hex = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        hex[i * 2] = HEX[v ushr 4]
        hex[i * 2 + 1] = HEX[v and 0x0F]
    }
    return String(hex)
}

private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')

private fun commonBytePrefix(a: ByteArray, b: ByteArray): Int {
    val limit = minOf(a.size, b.size)
    for (index in 0 until limit) if (a[index] != b[index]) return index
    return limit
}

private fun <T> commonPrefix(a: List<T>, b: List<T>): Int {
    val limit = minOf(a.size, b.size)
    for (index in 0 until limit) if (a[index] != b[index]) return index
    return limit
}
