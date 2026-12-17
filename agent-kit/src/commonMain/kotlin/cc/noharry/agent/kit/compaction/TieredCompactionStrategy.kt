package cc.noharry.agent.kit.compaction

import cc.noharry.agent.kit.board.BoardSnapshot
import cc.noharry.agent.kit.coding.ExecutionEvidenceSnapshot
import cc.noharry.agent.session.CompactionRequest
import cc.noharry.agent.session.CompactionResult
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelMessage

/**
 * Ring-2 3-layer [CompactionStrategy]:
 * 1. **Layer 1 (Zero-LLM micro-prune)**: replaces old large tool outputs and older images beyond
 *    [TieredCompactionConfig.maxRetainedImages] with `.flog` refs while preserving balanced tool pairs.
 * 2. **Layer 2 (Structured V2 summary)**: preserves pinned first user objective, newest pair-balanced tail,
 *    and deterministic [ExecutionEvidenceSnapshot] + [BoardSnapshot] outside lossy prose under a UTF-8 byte cap.
 * 3. **Layer 3 (Optional remote compaction hook)**: delegates to [RemoteCompactionProvider] with strict
 *    tool-pair validation and safe fallback to Layer 2.
 */
@ExperimentalAgentRuntimeApi
class TieredCompactionStrategy(
    private val config: TieredCompactionConfig = TieredCompactionConfig(),
    private val evidenceProvider: (suspend () -> ExecutionEvidenceSnapshot?)? = null,
    private val boardProvider: (suspend () -> BoardSnapshot?)? = null,
    private val refResolver: ((messageIndex: Int, message: ModelMessage) -> FlogMessageRef?)? = null,
    private val remoteProvider: RemoteCompactionProvider? = null,
) : CompactionStrategy {

    override suspend fun compact(request: CompactionRequest): CompactionResult {
        val original = request.messages
        if (original.isEmpty() || CompactionSupport.estimateTotalChars(original, config.imageCharEstimate) <= request.targetMaxChars) {
            return CompactionResult(messages = original, compactedCount = 0)
        }

        val (microPruned, microCount) = applyLayer1MicroPrune(original)
        if (CompactionSupport.estimateTotalChars(microPruned, config.imageCharEstimate) <= request.targetMaxChars) {
            return CompactionResult(messages = microPruned, compactedCount = microCount)
        }

        val evidence = evidenceProvider?.invoke()
        val board = boardProvider?.invoke()
        val layer2 = applyLayer2StructuredSummary(microPruned, request.targetMaxChars, evidence, board)
        val stillOverBudget = CompactionSupport.estimateTotalChars(layer2.messages, config.imageCharEstimate) > request.targetMaxChars

        if (remoteProvider != null && (stillOverBudget || config.preferRemoteWhenAvailable)) {
            val remote = tryLayer3Remote(request, layer2.summaryText.orEmpty())
            if (remote != null) return remote
        }
        return layer2
    }

    private fun applyLayer1MicroPrune(messages: List<ModelMessage>): Pair<List<ModelMessage>, Int> {
        val groups = CompactionSupport.groupProtocolUnits(messages)
        val tailStartGroup = (groups.size - config.retainedTailGroups).coerceAtLeast(1)
        val protectedTailStartMsg = groups.take(tailStartGroup).sumOf { it.size }
        val keepImagesAt = selectRetainedImagePositions(messages, config.maxRetainedImages)

        var prunedCount = 0
        val updated = messages.mapIndexed { idx, msg ->
            val afterImages = pruneMessageImages(idx, msg, keepImagesAt)
            val afterTool = pruneOldToolOutput(idx, protectedTailStartMsg, afterImages)
            if (afterTool != msg) prunedCount += 1
            afterTool
        }
        return updated to prunedCount
    }

    private fun pruneMessageImages(idx: Int, msg: ModelMessage, keepImagesAt: Set<Pair<Int, Int>>): ModelMessage {
        if (msg.images.isEmpty()) return msg
        val kept = mutableListOf<cc.noharry.agent.spi.model.ModelImage>()
        val notes = mutableListOf<String>()
        msg.images.forEachIndexed { imgIdx, img ->
            if ((idx to imgIdx) in keepImagesAt) {
                kept += img
            } else {
                val refTag = refResolver?.invoke(idx, msg)?.formatTag() ?: "messageIndex=$idx"
                notes += "[image pruned: sha256=${img.sha256.take(12)}, $refTag]"
            }
        }
        if (notes.isEmpty()) return msg
        val content = if (msg.content.isBlank()) notes.joinToString("\n") else "${msg.content}\n${notes.joinToString("\n")}"
        return msg.copy(content = content, images = kept)
    }

    private fun pruneOldToolOutput(idx: Int, protectedStart: Int, msg: ModelMessage): ModelMessage {
        if (idx >= protectedStart || msg.role != "tool" || msg.content.length <= config.microPruneOutputChars) return msg
        val refTag = refResolver?.invoke(idx, msg)?.formatTag() ?: "messageIndex=$idx"
        val head = CompactionSupport.takeSurrogateSafePrefix(msg.content, config.microPruneHeadChars).trimEnd()
        val placeholder = if (head.isNotEmpty()) "$head\n[tool output pruned: originalChars=${msg.content.length}, $refTag]"
        else "[tool output pruned: originalChars=${msg.content.length}, $refTag]"
        return msg.copy(content = placeholder)
    }

    private fun applyLayer2StructuredSummary(
        messages: List<ModelMessage>,
        targetMaxChars: Int,
        evidence: ExecutionEvidenceSnapshot?,
        board: BoardSnapshot?,
    ): CompactionResult {
        val objIdx = messages.indexOfFirst { it.role == "user" && it.toolCallId == null }
        val objective = objIdx.takeIf { it >= 0 }?.let { messages[it] }
        val groups = CompactionSupport.groupProtocolUnits(messages.filterIndexed { idx, _ -> idx != objIdx })
        val (prefixGroups, tailGroups) = splitForBudget(groups, objective, targetMaxChars)
        val compactedPrefix = prefixGroups.flatten()
        val retainedTail = tailGroups.flatten()
        val used = CompactionSupport.estimateTotalChars(retainedTail, config.imageCharEstimate) +
            (objective?.let { CompactionSupport.estimateMessageChars(it, config.imageCharEstimate) } ?: 0)
        val summaryBudget = minOf(config.maxSummaryUtf8Bytes, (targetMaxChars - used).coerceAtLeast(256))
        val summary = CompactionSupport.renderStructuredSummary(
            objective, evidence, board, compactedPrefix, summaryBudget, config.previewChars,
        )
        val assembled = buildList {
            if (objective != null) add(objective)
            if (summary.isNotBlank()) add(ModelMessage(role = "user", content = summary))
            addAll(retainedTail)
        }
        val safe = if (CompactionSupport.hasBalancedToolPairs(assembled)) assembled
        else listOfNotNull(objective, summary.takeIf { it.isNotBlank() }?.let { ModelMessage(role = "user", content = it) })
        return CompactionResult(messages = safe, compactedCount = compactedPrefix.size, summaryText = summary)
    }

    private fun splitForBudget(
        groups: List<List<ModelMessage>>,
        pinnedObjective: ModelMessage?,
        targetMaxChars: Int,
    ): Pair<List<List<ModelMessage>>, List<List<ModelMessage>>> {
        if (groups.size <= 1) return emptyList<List<ModelMessage>>() to groups
        val objChars = pinnedObjective?.let { CompactionSupport.estimateMessageChars(it, config.imageCharEstimate) } ?: 0
        val maxTailChars = ((targetMaxChars - objChars) * 6 / 10).coerceAtLeast(256)
        val maxTailGroups = minOf(config.retainedTailGroups, groups.size - 1)

        var tailCount = 0
        var tailChars = 0
        for (i in groups.lastIndex downTo (groups.size - maxTailGroups)) {
            val gChars = CompactionSupport.estimateTotalChars(groups[i], config.imageCharEstimate)
            if (tailCount > 0 && tailChars + gChars > maxTailChars) break
            tailCount += 1
            tailChars += gChars
        }
        if (tailCount == 0) tailCount = 1
        val split = (groups.size - tailCount).coerceAtLeast(0)
        return groups.subList(0, split) to groups.subList(split, groups.size)
    }

    private suspend fun tryLayer3Remote(request: CompactionRequest, structuredContext: String): CompactionResult? {
        val candidate = runCatching { remoteProvider?.compact(request, structuredContext) }.getOrNull() ?: return null
        if (candidate.messages.isEmpty()) return null
        if (!CompactionSupport.hasBalancedToolPairs(candidate.messages)) return null
        return candidate
    }

    private fun selectRetainedImagePositions(messages: List<ModelMessage>, limit: Int): Set<Pair<Int, Int>> {
        if (limit <= 0) return emptySet()
        val kept = LinkedHashSet<Pair<Int, Int>>()
        for (msgIdx in messages.lastIndex downTo 0) {
            val imgs = messages[msgIdx].images
            for (imgIdx in imgs.lastIndex downTo 0) {
                kept += (msgIdx to imgIdx)
                if (kept.size >= limit) return kept
            }
        }
        return kept
    }
}
