package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.spi.model.ModelMessage

/**
 * The surface's invariant (`docs/design/log-as-source-detail.md` 2.3): every assistant message with a tool call id is
 * immediately followed by the tool message with that id. The loop appends calls only together with their result or
 * placeholder, so the history needs no closers at a run's end; tests check it after every append, and debug builds at
 * every `run.finished`.
 *
 * One path of today's loop breaks it: a run's compaction that keeps its messages but drops what it may
 * (`HistoryCompactor`'s unchanged result past its budget) can leave a `list_dir` call without its result. The run's end
 * then closes such a call as 0.5's session history did ([closers]).
 */
internal object SurfaceInvariant {
    /** The indexes of the calls in [messages] that their result does not follow at once. */
    @JvmName("messageViolations")
    fun violations(messages: List<ModelMessage>): List<Int> =
        violations(messages.size) { index -> messages[index].let { Shown(it.role, it.toolCallId) } }

    /** The indexes of the calls in [nodes] that their result does not follow at once. */
    fun violations(nodes: List<HistoryNode>): List<Int> =
        violations(nodes.size) { index -> nodes[index].projected.let { Shown(it.role, it.toolCallId) } }

    /** Throws [IllegalStateException] naming the calls of [nodes] that break the invariant. */
    fun check(nodes: List<HistoryNode>) {
        val broken = violations(nodes)
        check(broken.isEmpty()) { "Calls without their result after them: " + broken.joinToString { nodes[it].id.toString() } }
    }

    /**
     * The edits that close the calls of [nodes] (a run's own, `HistoryState.run`: consecutive or not) that no tool
     * message among them answers: each gets [UNANSWERED_CALL_RESULT] right after it (`INSERT_AFTER`, reason `CLOSER`), as
     * 0.5's session history did when it recorded a run.
     */
    fun closers(nodes: List<HistoryNode>): List<HistoryEditRecord> {
        val answered = nodes.filter { it.projected.role == TOOL }.mapNotNullTo(HashSet()) { it.projected.toolCallId }
        return nodes.filter { it.projected.role == ASSISTANT && it.projected.toolCallId != null && it.projected.toolCallId !in answered }
            .map { node ->
                val result = LoggedMessage(
                    TOOL, LoggedText.Inline(UNANSWERED_CALL_RESULT), toolCallId = node.projected.toolCallId, toolName = node.projected.toolName,
                )
                HistoryEditRecord(EditOp.INSERT_AFTER, node.id, messages = listOf(MessageRecord(MessageOrigin.CLOSER, result)), reason = EditReason.CLOSER)
            }
    }

    private fun violations(size: Int, at: (Int) -> Shown): List<Int> = (0 until size).filter { index ->
        val message = at(index)
        if (message.role != ASSISTANT || message.toolCallId == null) return@filter false
        val next = if (index + 1 < size) at(index + 1) else null
        next == null || next.role != TOOL || next.toolCallId != message.toolCallId
    }

    private class Shown(val role: String, val toolCallId: String?)

    private const val ASSISTANT = "assistant"
    private const val TOOL = "tool"
}

/** The result a call left without one gets at its run's end ([SurfaceInvariant.closers]). */
internal const val UNANSWERED_CALL_RESULT = """{"ok":false,"status":"no_result","note":"The run ended before this call returned."}"""
