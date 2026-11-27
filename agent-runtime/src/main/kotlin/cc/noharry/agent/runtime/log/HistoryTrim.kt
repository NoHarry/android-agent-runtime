package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryRun
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText

/**
 * The history store's memory guard as edits of the log (`docs/design/log-as-source-detail.md` 2.3, "Other state",
 * reason `TRIM`), written right after a run's `run.started`, before its input's message, so that the newest run is the
 * one before. When the history's bytes exceed the limit, the runs before the newest lose their images (one
 * `STRIP_IMAGES`); when they still exceed it, the oldest runs go, one `REPLACE` with no messages each, until the bytes are
 * at most half the limit or only the newest is left. The bytes and the rule are those 0.5's session history kept.
 */
internal object HistoryTrim {
    /** At the start of [log]'s run, before its input: trims the runs before it, when they are over [limit]. */
    fun atRunStart(log: TurnLog, limit: Int) {
        log.edits(log.history { state -> edits(state.nodes, state.runs(), limit) })
    }

    /** The edits that bring [runs], the history [surface]'s runs oldest first, within [limit]; none when they are. */
    fun edits(surface: List<HistoryNode>, runs: List<HistoryRun>, limit: Int): List<HistoryEditRecord> {
        if (runs.sumOf { bytes(it.nodes) } <= limit) return emptyList()
        val edits = ArrayList<HistoryEditRecord>()
        val older = runs.dropLast(1)
        if (older.any { run -> run.nodes.any { it.message.images.isNotEmpty() } }) {
            edits += edit(EditOp.STRIP_IMAGES, surface, older.flatMap { it.nodes })
        }
        val kept = runs.mapIndexed { index, run -> if (index == runs.lastIndex) run.nodes.map { it.message } else run.nodes.map { withoutImages(it.message) } }
        var total = kept.sumOf(::messageBytes)
        if (total <= limit) return edits
        var removed = 0
        while (removed < runs.lastIndex && total > limit / 2) {
            edits += edit(EditOp.REPLACE, surface, runs[removed].nodes)
            total -= messageBytes(kept[removed])
            removed++
        }
        return edits
    }

    /** [op] from the first of [nodes] to the last, the other nodes of [surface] between them in `except`. */
    private fun edit(op: EditOp, surface: List<HistoryNode>, nodes: List<HistoryNode>): HistoryEditRecord {
        val ids = nodes.mapTo(HashSet()) { it.id }
        val first = surface.indexOfFirst { it.id == nodes.first().id }
        val last = surface.indexOfFirst { it.id == nodes.last().id }
        val except = surface.subList(first, last + 1).filter { it.id !in ids }.map { it.id }
        return HistoryEditRecord(op, nodes.first().id, nodes.last().id, reason = EditReason.TRIM, except = except)
    }

    private fun withoutImages(message: LoggedMessage): LoggedMessage {
        if (message.images.isEmpty()) return message
        return message.copy(images = emptyList(), content = LoggedText.Inline(message.content.text().ifBlank { IMAGE_OMITTED }))
    }

    private fun bytes(nodes: List<HistoryNode>): Long = messageBytes(nodes.map { it.message })

    /** What 0.5's session history counted of a run: every string of each message, and each image's bytes and names. */
    private fun messageBytes(run: List<LoggedMessage>): Long = run.sumOf { message ->
        listOfNotNull(
            message.role, message.content.text(), message.toolCallId, message.toolName, message.args?.text(), message.signature,
            message.reasoning?.text(), message.said,
        ).sumOf(::utf8) + message.additions.sumOf(::utf8) +
            message.images.sumOf { it.size + utf8(it.mediaType) + utf8(it.sourcePath) + utf8(it.detail) }
    }

    private fun LoggedText.text(): String = (this as? LoggedText.Inline)?.text ?: error("A history node holds no reference.")

    private fun utf8(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong()
}

/** What a trimmed message that was only images says in their place (`history.edit STRIP_IMAGES`). */
internal const val IMAGE_OMITTED = "[image omitted]"
