package cc.noharry.agent.kit.compaction

import cc.noharry.agent.kit.board.BoardSnapshot
import cc.noharry.agent.kit.coding.ExecutionEvidenceSnapshot
import cc.noharry.agent.session.CompactionRequest
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelMessage

/** Optional `.flog` pointer attached to pruned tool outputs or images in Layer 1 micro-pruning. */
@ExperimentalAgentRuntimeApi
data class FlogMessageRef(
    val eventSeq: Long,
    val objectId: String? = null,
) {
    fun formatTag(): String = buildString {
        append("eventSeq=").append(eventSeq)
        objectId?.takeIf { it.isNotBlank() }?.let { append(", objectId=").append(it) }
    }
}

/** Optional Layer 3 provider-native remote compaction hook (falls back to Layer 2 on error or invalid pairs). */
@ExperimentalAgentRuntimeApi
fun interface RemoteCompactionProvider {
    suspend fun compact(request: CompactionRequest, structuredContext: String): CompactionResult?
}

/** Tuning parameters for [TieredCompactionStrategy] across Layers 1, 2, and 3. */
@ExperimentalAgentRuntimeApi
data class TieredCompactionConfig(
    val microPruneOutputChars: Int = 2_000,
    val microPruneHeadChars: Int = 320,
    val maxRetainedImages: Int = 3,
    val retainedTailGroups: Int = 3,
    val maxSummaryUtf8Bytes: Int = 10_240,
    val previewChars: Int = 400,
    val imageCharEstimate: Int = 1_200,
    val preferRemoteWhenAvailable: Boolean = false,
) {
    init {
        require(microPruneOutputChars > 0) { "microPruneOutputChars must be positive." }
        require(microPruneHeadChars >= 0) { "microPruneHeadChars must not be negative." }
        require(maxRetainedImages >= 0) { "maxRetainedImages must not be negative." }
        require(retainedTailGroups >= 1) { "retainedTailGroups must be >= 1." }
        require(maxSummaryUtf8Bytes >= 256) { "maxSummaryUtf8Bytes must be >= 256." }
    }
}

/** Pure-KMP protocol-grouping, UTF-8/surrogate safety, and structured V2 summary helpers. */
internal object CompactionSupport {
    /** Groups messages into atomic units so assistant tool calls and their matching tool results never split. */
    fun groupProtocolUnits(messages: List<ModelMessage>): List<List<ModelMessage>> {
        val groups = mutableListOf<List<ModelMessage>>()
        var i = 0
        while (i < messages.size) {
            val msg = messages[i]
            if (msg.role == "assistant" && !msg.toolCallId.isNullOrBlank()) {
                val unit = mutableListOf<ModelMessage>()
                val callIds = LinkedHashSet<String>()
                while (i < messages.size && messages[i].role == "assistant" && !messages[i].toolCallId.isNullOrBlank()) {
                    unit += messages[i]
                    callIds += messages[i].toolCallId!!
                    i += 1
                }
                while (i < messages.size && messages[i].role == "tool" && messages[i].toolCallId in callIds) {
                    unit += messages[i]
                    i += 1
                }
                groups += unit
            } else {
                groups += listOf(msg)
                i += 1
            }
        }
        return groups
    }

    /** Verifies every assistant `toolCallId` is paired with a subsequent `tool` result and no orphan `tool` exists. */
    fun hasBalancedToolPairs(messages: List<ModelMessage>): Boolean {
        val pendingCalls = LinkedHashSet<String>()
        for (msg in messages) {
            if (msg.role == "assistant" && !msg.toolCallId.isNullOrBlank()) {
                pendingCalls += msg.toolCallId!!
            } else if (msg.role == "tool") {
                val id = msg.toolCallId ?: return false
                if (!pendingCalls.remove(id)) return false
            } else if (pendingCalls.isNotEmpty()) {
                return false
            }
        }
        return pendingCalls.isEmpty()
    }

    fun estimateMessageChars(msg: ModelMessage, imageCharEstimate: Int): Int =
        msg.content.length +
            (msg.toolArgumentsJson?.length ?: 0) +
            (msg.reasoningContent?.length ?: 0) +
            (msg.images.size * imageCharEstimate)

    fun estimateTotalChars(messages: List<ModelMessage>, imageCharEstimate: Int): Int =
        messages.sumOf { estimateMessageChars(it, imageCharEstimate) }

    fun takeSurrogateSafePrefix(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && text[end - 1].isHighSurrogate()) end -= 1
        return text.substring(0, end)
    }

    /** Truncates [text] so its UTF-8 encoding is at most [maxBytes] without splitting surrogate pairs. */
    fun takeUtf8BytesSurrogateSafe(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        if (text.encodeToByteArray().size <= maxBytes) return text
        val out = StringBuilder()
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val isPair = ch.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            val step = if (isPair) 2 else 1
            val cpBytes = when {
                isPair -> 4
                ch.isSurrogate() -> 3 // lone surrogate replaced by U+FFFD in UTF-8
                ch.code <= 0x7F -> 1
                ch.code <= 0x7FF -> 2
                else -> 3
            }
            if (usedBytes + cpBytes > maxBytes) break
            if (isPair) {
                out.append(ch).append(text[i + 1])
            } else if (!ch.isSurrogate()) {
                out.append(ch)
            } else {
                out.append('\uFFFD')
            }
            usedBytes += cpBytes
            i += step
        }
        return out.toString()
    }

    /** Builds a deterministic structured V2 checkpoint preserving evidence & board state outside prose. */
    fun renderStructuredSummary(
        objective: ModelMessage?,
        evidence: ExecutionEvidenceSnapshot?,
        board: BoardSnapshot?,
        compactedMessages: List<ModelMessage>,
        maxUtf8Bytes: Int,
        previewChars: Int,
    ): String {
        val fixedSections = renderFixedSections(objective, evidence, board)
        val remainingBytes = (maxUtf8Bytes - fixedSections.encodeToByteArray().size - 64).coerceAtLeast(0)
        val proseBlock = if (remainingBytes > 64 && compactedMessages.isNotEmpty()) {
            takeUtf8BytesSurrogateSafe(renderProseHighlights(compactedMessages, previewChars), remainingBytes)
        } else {
            ""
        }
        return takeUtf8BytesSurrogateSafe((fixedSections + proseBlock).trim(), maxUtf8Bytes)
    }

    private fun renderFixedSections(
        objective: ModelMessage?,
        evidence: ExecutionEvidenceSnapshot?,
        board: BoardSnapshot?,
    ): String = buildString {
        appendLine("## Context Compaction Summary (V2)")
        objective?.content?.trim()?.takeIf { it.isNotEmpty() }?.let {
            appendLine("### Original Objective (Pinned)")
            appendLine(takeSurrogateSafePrefix(it.replace('\n', ' '), 600))
            appendLine()
        }
        evidence?.renderPromptSummary()?.takeIf { it.isNotBlank() }?.let {
            appendLine("### Authoritative Execution Evidence")
            appendLine(it)
            appendLine()
        }
        board?.renderPromptSummary()?.takeIf { it.isNotBlank() }?.let {
            appendLine("### Shared Task Board & Mailbox")
            appendLine(it)
            appendLine()
        }
    }

    private fun renderProseHighlights(compactedMessages: List<ModelMessage>, previewChars: Int): String = buildString {
        appendLine("### Compacted Turn Highlights (${compactedMessages.size} messages)")
        for (msg in compactedMessages.takeLast(16)) {
            val label = msg.toolName?.takeIf { it.isNotBlank() }?.let { "${msg.role}[$it]" } ?: msg.role
            val preview = msg.content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString(" ").let { takeSurrogateSafePrefix(it, previewChars) }
            if (preview.isNotEmpty()) appendLine("- $label: $preview")
        }
    }
}
