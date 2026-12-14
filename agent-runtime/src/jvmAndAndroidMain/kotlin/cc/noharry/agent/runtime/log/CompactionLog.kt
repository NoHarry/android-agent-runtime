@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.CompactionRange
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest

/**
 * How the compactors log what they do in a thread's run (`docs/design/log-as-source-detail.md` 2.3): the summariser's
 * request over a range of the history's nodes (`model.request` of purpose `COMPACTION`), and the result as one
 * `history.edit` ([SurfaceEdits.between]). [round] is the run's model round it happens after (0 before the run's first);
 * [systemParts] splits a system prompt into the parts the header logs.
 */
internal class CompactionLog(
    private val calls: ModelCalls,
    private val round: Int,
    private val client: ModelClient?,
    private val systemParts: (String) -> List<String>,
) {
    private val log: TurnLog = calls.turnLog

    /** Whether the run already replaced earlier runs by a checkpoint: one conversation compaction a run. */
    fun checkpointed(): Boolean = log.history { state -> state.checkpointed(log.span.span) }

    /** The input tokens of the history's latest round taken (P1): before the run's first, the previous run's last. */
    fun lastInputTokens(): Long? = log.history { state -> state.lastInputTokens }

    /** The active surface, in prompt order, without fetching images. */
    fun nodes(): List<HistoryNode> = log.history { it.nodes }

    fun originalToolSeq(node: HistoryNode): Long? = log.log.originalToolSeq(node)

    /** Only the result text changes. Keep the call pairing, image references and round origin. */
    fun clearResult(node: HistoryNode, pointer: String) {
        val p = node.projected
        val replacement = LoggedMessage(
            role = p.role,
            content = LoggedText.Inline(pointer),
            images = p.images,
            toolCallId = p.toolCallId,
            toolName = p.toolName,
            args = p.args?.let { LoggedText.Inline(node.resolveText(it)) },
            signature = p.signature,
            reasoning = p.reasoning?.let { LoggedText.Inline(node.resolveText(it)) },
            said = p.said,
            additions = p.additions,
        )
        val result = MessageRecord(MessageOrigin.ROUND, replacement)
        log.append(HistoryEditRecord(EditOp.REPLACE, node.id, node.id, listOf(result), EditReason.COMPACTION))
    }

    /** The history's runs before the run's own, oldest first, their messages with their images read. */
    fun earlierRuns(): List<EarlierRun> = log.history { state ->
        val own = state.chainOf(log.span.span)
        state.runs().filter { it.span?.let(state::chainOf) != own }
            .map { run -> EarlierRun(run.nodes, state.modelMessages(run.nodes, log.blobs)) }
    }

    /** The messages of the runs before the run's own, images left out: for their size. */
    fun earlierText(): List<ModelMessage> = log.history { state ->
        val own = state.chainOf(log.span.span)
        val nodes = state.nodes.filter { node -> node.span?.let(state::chainOf) != own }
        state.textMessages(nodes, log.blobs)
    }

    /** The run's own nodes: its span's, and those of the spans that continue it (`HistoryState.run`). */
    fun ownNodes(): List<HistoryNode> = log.history { state -> state.run(log.span.span).nodes }

    /** The run's own messages, their images read: what the run's compactor rewrites. */
    fun ownMessages(): List<ModelMessage> = log.history { state -> state.modelMessages(state.run(log.span.span).nodes, log.blobs) }

    /** The run's own messages, images left out: for their size. */
    fun ownText(): List<ModelMessage> = log.history { state -> state.textMessages(state.run(log.span.span).nodes, log.blobs) }

    /**
     * The conversation compactor's request over the first [count] of [nodes] (the earlier runs it summarises,
     * template `CHECKPOINT_V2`); a request of the client's prepared and logged. Null when there are fewer nodes.
     */
    suspend fun checkpoint(client: ModelClient, request: ModelRequest, nodes: List<HistoryNode>, count: Int): SentRequest? {
        if (count <= 0 || count > nodes.size) return null
        val range = range(nodes.take(count), CompactionTemplate.CHECKPOINT_V2)
        return calls.checkpoint(client, request, request.system?.let(systemParts).orEmpty(), round, range)
    }

    /** The run compactor's request over [nodes], the run's own (template `RUN_SUMMARY`), with the client's wire profile. */
    suspend fun runSummary(request: ModelRequest, nodes: List<HistoryNode>): SentRequest? {
        if (nodes.isEmpty()) return null
        return calls.runSummary(request, round, range(nodes, CompactionTemplate.RUN_SUMMARY), client?.wireProfile(request).orEmpty())
    }

    /** [nodes] became [wanted] (a compactor's result): the edit, when anything changed. */
    fun replaced(nodes: List<HistoryNode>, wanted: List<ModelMessage>) {
        if (nodes.isEmpty()) return
        val surface = log.history { state -> state.nodes }
        SurfaceEdits.between(surface, nodes, wanted, MessageOrigin.SUMMARY, EditReason.COMPACTION, log::putImage)?.let { log.append(it) }
    }

    /** [nodes]' range in the history, the other nodes between them named in `except`. */
    private fun range(nodes: List<HistoryNode>, template: CompactionTemplate): CompactionRange {
        val surface = log.history { state -> state.nodes }
        val ids = nodes.mapTo(HashSet()) { it.id }
        val first = surface.indexOfFirst { it.id == nodes.first().id }
        val last = surface.indexOfFirst { it.id == nodes.last().id }
        val except = surface.subList(first, last + 1).filter { it.id !in ids }.map { it.id }
        return CompactionRange(nodes.first().id, nodes.last().id, template.id, except)
    }
}

/** A run before the current one: its [nodes] in the history and their [messages], images read. */
internal class EarlierRun(val nodes: List<HistoryNode>, val messages: List<ModelMessage>)
