package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION_V2
import cc.noharry.agent.kernel.core.context.HistoryCompactor
import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.CompactionRange
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest

/**
 * The fixed texts and shapes of the summariser's requests, by the number `model.request.compaction.template` logs
 * (`docs/design/log-as-source-detail.md` 2.3). A change of a template's text or shape takes a new number, and the old
 * one stays, so that logged requests still rebuild; numbers are never reused.
 */
internal enum class CompactionTemplate(val id: Int) {
    /**
     * `ConversationCompactor`'s checkpoint of the session's oldest runs: the range's messages as they are, without
     * the image view, then [CONVERSATION_COMPACTION_INSTRUCTION], under the header in force.
     */
    CHECKPOINT(1),

    /**
     * `HistoryCompactor`'s summary of a run's own messages (the range, another run's nodes excepted): their
     * compressible part, old read-only results folded, as one message under the compactor's own prompt, with no tools,
     * model or cache key ([RunSummaryTemplate], a frozen copy of [HistoryCompactor.summaryRequest]); the header is not
     * read, and the request's `model.request` carries the client's wire profile.
     */
    RUN_SUMMARY(2),
    /** Checkpoint retaining corrections, exact identifiers and tool outcomes. */
    CHECKPOINT_V2(3),
    ;

    companion object {
        /** The template [id] names; throws [RecordFormatException] for a number this build does not know. */
        fun of(id: Int): CompactionTemplate =
            entries.firstOrNull { it.id == id } ?: throw RecordFormatException("unknown compaction template $id")
    }
}

/** The summariser's requests, rebuilt from P1's state (2.3, 2.4). */
internal object CompactionRequests {
    /**
     * The request a `model.request` of purpose `COMPACTION` over [range] sends when [state] is P1's state before it. A
     * run summary reads no image: its source holds none.
     */
    fun build(state: HistoryState, range: CompactionRange, blobs: BlobSource): ModelRequest {
        val nodes = state.nodesIn(range.from, range.to, range.except)
        val instruction = when (CompactionTemplate.of(range.template)) {
            CompactionTemplate.CHECKPOINT -> CONVERSATION_COMPACTION_INSTRUCTION
            CompactionTemplate.CHECKPOINT_V2 -> CONVERSATION_COMPACTION_INSTRUCTION_V2
            CompactionTemplate.RUN_SUMMARY ->
                return RunSummaryTemplate.request(nodes.map { it.textMessage() })
        }
        val header = checkNotNull(state.header) { "No request.header is in force." }
        return header.request(nodes.map { it.toModelMessage(blobs) } + ModelMessage(role = "user", content = instruction))
    }
}
