@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.session

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelMessage

/** Context supplied to a Ring-2 [CompletionHook] when a turn proposes to finish. */
@ExperimentalAgentRuntimeApi
data class CompletionCheckContext(
    val sessionId: SessionId,
    val turnId: TurnId,
    val round: Int,
    val proposedResponse: String,
    val toolCallCount: Int,
    val hasUnresolvedObligations: Boolean,
    val remainingBudgetMillis: Long? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(round >= 0) { "round must not be negative." }
        require(toolCallCount >= 0) { "toolCallCount must not be negative." }
    }
}

/** Verdict returned by a [CompletionHook]. Cannot override kernel obligations, deadlines, or cancellation. */
@ExperimentalAgentRuntimeApi
sealed interface CompletionDecision {
    @ExperimentalAgentRuntimeApi
    data object Allow : CompletionDecision

    @ExperimentalAgentRuntimeApi
    data class Challenge(val reason: String, val promptHint: String) : CompletionDecision {
        init {
            require(reason.isNotBlank()) { "Challenge reason must not be blank." }
            require(promptHint.isNotBlank()) { "Challenge promptHint must not be blank." }
        }
    }

    @ExperimentalAgentRuntimeApi
    data class Reject(val reason: String) : CompletionDecision {
        init { require(reason.isNotBlank()) { "Reject reason must not be blank." } }
    }
}

/**
 * Generic post-round completion gate hook.
 *
 * Kernel precedence rule: a [CompletionHook] may challenge or reject completion, but can NEVER override
 * kernel-mandatory unresolved obligations, expired deadlines, or explicit turn interruption.
 */
@ExperimentalAgentRuntimeApi
fun interface CompletionHook {
    suspend fun check(context: CompletionCheckContext): CompletionDecision
}

/** Bounded request passed once at turn start to a Ring-2 [ContextContributor]. */
@ExperimentalAgentRuntimeApi
data class ContextContributionRequest(
    val sessionId: SessionId,
    val turnId: TurnId,
    val scene: String? = null,
    val workspaceId: String? = null,
    val maxChars: Int,
) {
    init { require(maxChars >= 0) { "maxChars must not be negative." } }
}

/** Immutable prompt-prefix contribution snapshotted once at turn start for stable prompt caching. */
@ExperimentalAgentRuntimeApi
data class ContextContribution(
    val namespace: String,
    val systemBlocks: List<String> = emptyList(),
    val prefixMessages: List<ModelMessage> = emptyList(),
) {
    init { require(namespace.isNotBlank()) { "ContextContribution namespace must not be blank." } }
}

/** Supplies bounded prompt-prefix blocks or messages captured once at turn start. */
@ExperimentalAgentRuntimeApi
fun interface ContextContributor {
    suspend fun contribute(request: ContextContributionRequest): ContextContribution?
}

/** Input passed to a pluggable [CompactionStrategy] when history exceeds its configured budget. */
@ExperimentalAgentRuntimeApi
data class CompactionRequest(
    val sessionId: SessionId,
    val turnId: TurnId,
    val messages: List<ModelMessage>,
    val targetMaxChars: Int,
) {
    init { require(targetMaxChars > 0) { "targetMaxChars must be positive." } }
}

/** Result returned by a [CompactionStrategy]; kernel falls back safely if strategy fails or breaks tool pairs. */
@ExperimentalAgentRuntimeApi
data class CompactionResult(
    val messages: List<ModelMessage>,
    val compactedCount: Int,
    val summaryText: String? = null,
) {
    init { require(compactedCount >= 0) { "compactedCount must not be negative." } }
}

/** Pure strategy invoked when conversation history exceeds its budget, with safe kernel fallback. */
@ExperimentalAgentRuntimeApi
fun interface CompactionStrategy {
    suspend fun compact(request: CompactionRequest): CompactionResult
}

/** Durability tier requested by a Ring-2 [ExtensionContribution] commit. */
@ExperimentalAgentRuntimeApi
enum class ExtensionDurability {
    BUFFERED,
    BARRIER,
    STRICT,
}

/** One namespaced durable event carried inside an [ExtensionContribution]. */
@ExperimentalAgentRuntimeApi
data class ExtensionEventRecord(
    val namespace: String,
    val eventType: String,
    val payloadJson: String,
    val turnId: TurnId? = null,
    val spanId: String? = null,
) {
    init {
        require(namespace.isNotBlank()) { "namespace must not be blank." }
        require(eventType.isNotBlank()) { "eventType must not be blank." }
    }
}

/** Durable work item enqueued atomically alongside extension events. */
@ExperimentalAgentRuntimeApi
data class ExtensionWorkRequest(
    val deliveryId: String,
    val targetStream: String,
    val kind: String,
    val payloadJson: String,
) {
    init {
        require(deliveryId.isNotBlank()) { "deliveryId must not be blank." }
        require(targetStream.isNotBlank()) { "targetStream must not be blank." }
        require(kind.isNotBlank()) { "kind must not be blank." }
    }
}

/** Atomic Ring-2 extension mutation submitted exclusively through the kernel's `TreeCoordinator`. */
@ExperimentalAgentRuntimeApi
data class ExtensionContribution(
    val operationId: String,
    val streamId: String,
    val events: List<ExtensionEventRecord> = emptyList(),
    val work: List<ExtensionWorkRequest> = emptyList(),
    val durability: ExtensionDurability = ExtensionDurability.BARRIER,
    val expectedHeadSeq: Long? = null,
) {
    init {
        require(operationId.isNotBlank()) { "operationId must not be blank." }
        require(streamId.isNotBlank()) { "streamId must not be blank." }
        require(expectedHeadSeq == null || expectedHeadSeq >= 0L) { "expectedHeadSeq must not be negative." }
    }
}
