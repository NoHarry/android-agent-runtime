@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.session.CompactionRequest
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.coroutines.CancellationException

/** Immutable turn-start prefix captured once per turn so prompt cache prefixes never drift mid-turn. */
internal data class CapturedPrefix(
    val systemPrompt: String,
    val prefixMessages: List<ModelMessage>,
)

/** Assembled model request paired with compaction and header-digest telemetry for durable logging. */
internal data class AssembledPrompt(
    val request: ModelRequest,
    val compacted: Boolean,
    val beforeMessages: Int,
    val afterMessages: Int,
    val summaryChars: Int,
    val headerDigest: String,
    val compactedHistory: List<ModelMessage> = emptyList(),
)

/**
 * Append-only stable-prefix prompt assembler for Ring-1 turns.
 *
 * - Captures [ContextContributor] blocks ONCE at turn start under a strict char budget.
 * - Invokes optional Ring-2 [CompactionStrategy] only when history exceeds [maxHistoryChars],
 *   falling back safely to a tool-pair-preserving kernel window if strategy fails or orphans pairs.
 */
internal class PromptAssembler(
    private val systemInstructions: String = "",
    private val contextContributors: List<ContextContributor> = emptyList(),
    private val compactionStrategy: CompactionStrategy? = null,
    private val maxHistoryChars: Int = 120_000,
    private val maxContextContributorChars: Int = 16_000,
) {
    suspend fun captureTurnStartPrefix(
        sessionId: SessionId,
        turnId: TurnId,
        scene: String? = null,
        workspaceId: String? = null,
        sessionInstructions: String? = null,
        contributorsOverride: List<ContextContributor>? = null,
    ): CapturedPrefix {
        var remaining = maxContextContributorChars
        val blocks = mutableListOf<String>()
        if (systemInstructions.isNotBlank()) blocks += systemInstructions.trim()
        if (!sessionInstructions.isNullOrBlank()) blocks += sessionInstructions.trim()
        val extraMessages = mutableListOf<ModelMessage>()
        val activeContributors = contributorsOverride ?: contextContributors
        for (contributor in activeContributors) {
            if (remaining <= 0) break
            val req = ContextContributionRequest(sessionId, turnId, scene, workspaceId, remaining)
            val contribution = try {
                contributor.contribute(req)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            } ?: continue
            remaining = appendContribution(contribution, remaining, blocks, extraMessages)
        }
        return CapturedPrefix(blocks.joinToString("\n\n"), extraMessages)
    }

    suspend fun assemble(
        sessionId: SessionId,
        turnId: TurnId,
        prefix: CapturedPrefix,
        history: List<ModelMessage>,
        challengeHints: List<String>,
        tools: List<ModelTool>,
        modelRef: ModelRef?,
        reasoningEffort: String? = null,
        compactionOverride: CompactionStrategy? = null,
    ): ModelRequest = assembleDetailed(
        sessionId, turnId, prefix, history, challengeHints, tools, modelRef, reasoningEffort, compactionOverride,
    ).request

    suspend fun assembleDetailed(
        sessionId: SessionId,
        turnId: TurnId,
        prefix: CapturedPrefix,
        history: List<ModelMessage>,
        challengeHints: List<String>,
        tools: List<ModelTool>,
        modelRef: ModelRef?,
        reasoningEffort: String? = null,
        compactionOverride: CompactionStrategy? = null,
    ): AssembledPrompt {
        val outcome = compactWithTelemetry(sessionId, turnId, history, compactionOverride)
        val messages = buildList {
            if (prefix.systemPrompt.isNotBlank()) add(ModelMessage(role = "system", content = prefix.systemPrompt))
            addAll(prefix.prefixMessages)
            addAll(outcome.messages)
            for (hint in challengeHints) {
                add(ModelMessage(role = "user", content = hint))
            }
        }
        val request = ModelRequest(messages = messages, tools = tools, modelRef = modelRef, reasoningEffort = reasoningEffort)
        val digest = computeHeaderDigest(prefix.systemPrompt, tools, modelRef, reasoningEffort)
        return AssembledPrompt(
            request = request,
            compacted = outcome.compacted,
            beforeMessages = history.size,
            afterMessages = outcome.messages.size,
            summaryChars = outcome.summaryChars,
            headerDigest = digest,
            compactedHistory = outcome.messages,
        )
    }

    internal suspend fun compactIfNeeded(
        sessionId: SessionId,
        turnId: TurnId,
        history: List<ModelMessage>,
        compactionOverride: CompactionStrategy? = null,
    ): List<ModelMessage> = compactWithTelemetry(sessionId, turnId, history, compactionOverride).messages

    private data class CompactOutcome(val messages: List<ModelMessage>, val compacted: Boolean, val summaryChars: Int)

    private suspend fun compactWithTelemetry(
        sessionId: SessionId,
        turnId: TurnId,
        history: List<ModelMessage>,
        compactionOverride: CompactionStrategy? = null,
    ): CompactOutcome {
        if (estimateChars(history) <= maxHistoryChars) return CompactOutcome(history, compacted = false, summaryChars = 0)
        val strategy = compactionOverride ?: compactionStrategy
        if (strategy != null) {
            val result = try {
                strategy.compact(CompactionRequest(sessionId, turnId, history, maxHistoryChars))
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
            if (result != null && result.messages.isNotEmpty() && hasBalancedToolPairs(result.messages)) {
                val bounded = enforceHardCharBudget(result.messages, maxHistoryChars)
                return CompactOutcome(bounded, compacted = true, summaryChars = result.summaryText?.length ?: 0)
            }
        }
        val trimmed = enforceHardCharBudget(history, maxHistoryChars)
        return CompactOutcome(trimmed, compacted = true, summaryChars = 0)
    }

    private fun appendContribution(
        contribution: ContextContribution,
        budgetChars: Int,
        blocks: MutableList<String>,
        extraMessages: MutableList<ModelMessage>,
    ): Int {
        var remaining = budgetChars
        for (block in contribution.systemBlocks) {
            if (remaining <= 0) break
            val clipped = block.take(remaining)
            if (clipped.isNotBlank()) {
                blocks += clipped
                remaining -= clipped.length
            }
        }
        for (msg in contribution.prefixMessages) {
            if (remaining <= 0) break
            val clipped = msg.content.take(remaining)
            extraMessages += msg.copy(content = clipped)
            remaining -= clipped.length
        }
        return remaining
    }

    companion object {
        internal fun estimateChars(messages: List<ModelMessage>): Int =
            messages.sumOf { it.content.length + (it.toolArgumentsJson?.length ?: 0) + (it.assistantText.length) }

        /** Verifies no orphan `tool(toolCallId)` or unmatched `assistant(toolCallId)` pair exists. */
        internal fun hasBalancedToolPairs(messages: List<ModelMessage>): Boolean {
            val openCalls = linkedSetOf<String>()
            for (msg in messages) {
                val callId = msg.toolCallId?.takeIf(String::isNotBlank) ?: continue
                when (msg.role) {
                    "assistant" -> openCalls += callId
                    "tool" -> if (!openCalls.remove(callId)) return false
                }
            }
            return openCalls.isEmpty()
        }

        /** Safe kernel fallback keeping the first user objective and newest balanced suffix under [targetChars]. */
        internal fun fallbackPairSafeTrim(history: List<ModelMessage>, targetChars: Int): List<ModelMessage> {
            if (history.size <= 2) return history
            val firstUser = history.firstOrNull { it.role == "user" }
            val groups = groupAtomicTurns(history)
            val kept = ArrayDeque<List<ModelMessage>>()
            var chars = firstUser?.content?.length ?: 0
            for (i in groups.lastIndex downTo 0) {
                val g = groups[i]
                val gChars = estimateChars(g)
                if (kept.isNotEmpty() && chars + gChars > targetChars) break
                kept.addFirst(g)
                chars += gChars
            }
            val result = mutableListOf<ModelMessage>()
            if (firstUser != null && kept.firstOrNull()?.firstOrNull() !== firstUser) result += firstUser
            kept.forEach { result.addAll(it) }
            return result
        }

        /** Guarantees final history NEVER exceeds [targetChars], preserving balanced tool pairs. */
        internal fun enforceHardCharBudget(messages: List<ModelMessage>, targetChars: Int): List<ModelMessage> {
            if (estimateChars(messages) <= targetChars) return messages
            val trimmed = fallbackPairSafeTrim(messages, targetChars)
            if (estimateChars(trimmed) <= targetChars) return trimmed
            return clipOversizedMessages(trimmed, targetChars)
        }

        private const val TRUNCATED_ARGS_JSON = """{"_truncated":true}"""

        private fun clipOversizedMessages(messages: List<ModelMessage>, targetChars: Int): List<ModelMessage> {
            var remaining = targetChars
            return messages.mapIndexed { idx, msg ->
                val slotsLeft = (messages.size - idx).coerceAtLeast(1)
                val share = (remaining / slotsLeft).coerceAtLeast(0)
                val rawArgs = msg.toolArgumentsJson
                val clippedArgs = when {
                    rawArgs == null || rawArgs.length <= share -> rawArgs
                    share >= TRUNCATED_ARGS_JSON.length -> TRUNCATED_ARGS_JSON
                    else -> "{}"
                }
                val argsLen = clippedArgs?.length ?: 0
                val availForText = (share - argsLen).coerceAtLeast(0)
                val clippedContent = if (msg.content.length <= availForText) msg.content else msg.content.take(availForText)
                val availAssist = (availForText - clippedContent.length).coerceAtLeast(0)
                val clippedAssist = if (msg.assistantText.length <= availAssist) msg.assistantText else msg.assistantText.take(availAssist)
                val out = msg.copy(content = clippedContent, assistantText = clippedAssist, toolArgumentsJson = clippedArgs)
                remaining = (remaining - estimateChars(listOf(out))).coerceAtLeast(0)
                out
            }
        }

        internal fun computeHeaderDigest(
            systemPrompt: String,
            tools: List<ModelTool>,
            modelRef: ModelRef?,
            reasoningEffort: String? = null,
        ): String {
            var h = 0xcbf29ce484222325uL
            fun mix(s: String) {
                for (c in s) h = (h xor c.code.toULong()) * 0x100000001b3uL
                h = (h xor 0xffuL) * 0x100000001b3uL
            }
            mix(systemPrompt)
            modelRef?.let { mix(it.providerId); mix(it.modelId); it.variant?.let(::mix) }
            reasoningEffort?.let(::mix)
            tools.forEach { mix(it.name); mix(it.description); mix(it.schemaJson) }
            return h.toString(16).padStart(16, '0')
        }

        private fun groupAtomicTurns(messages: List<ModelMessage>): List<List<ModelMessage>> {
            val groups = mutableListOf<List<ModelMessage>>()
            var i = 0
            while (i < messages.size) {
                val msg = messages[i]
                val callId = msg.toolCallId?.takeIf { msg.role == "assistant" && it.isNotBlank() }
                if (callId != null) {
                    val block = mutableListOf(msg)
                    val open = linkedSetOf(callId)
                    i++
                    while (i < messages.size && open.isNotEmpty()) {
                        val next = messages[i++]
                        block += next
                        val nextId = next.toolCallId?.takeIf(String::isNotBlank)
                        if (next.role == "assistant" && nextId != null) open += nextId
                        if (next.role == "tool" && nextId != null) open -= nextId
                    }
                    groups += block
                } else {
                    groups += listOf(msg)
                    i++
                }
            }
            return groups
        }
    }
}
