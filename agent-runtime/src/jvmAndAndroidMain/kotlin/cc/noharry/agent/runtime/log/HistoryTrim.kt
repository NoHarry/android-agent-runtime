package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.projections.HistoryRun
import cc.noharry.agent.runtime.log.projections.ProjectedMessage
import cc.noharry.agent.runtime.log.projections.ProjectedText
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord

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
        if (older.any { run -> run.nodes.any { it.projected.images.isNotEmpty() } }) {
            edits += edit(EditOp.STRIP_IMAGES, surface, older.flatMap { it.nodes })
        }
        val kept = runs.mapIndexed { index, run -> if (index == runs.lastIndex) run.nodes.map { it.projected } else run.nodes.map { withoutImages(it) } }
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

    private fun withoutImages(node: HistoryNode): ProjectedMessage {
        val message = node.projected
        if (message.images.isEmpty()) return message
        val nextContent = when (val content = message.content) {
            is ProjectedText.Inline -> ProjectedText.Inline(content.text.ifBlank { IMAGE_OMITTED })
            is ProjectedText.BlobRef -> if (content.bytes == 0 || node.resolveText(content).isBlank()) {
                ProjectedText.Inline(IMAGE_OMITTED)
            } else {
                content
            }
        }
        return message.copy(images = emptyList(), content = nextContent)
    }

    private fun bytes(nodes: List<HistoryNode>): Long = messageBytes(nodes.map { it.projected })

    /** What 0.5's session history counted of a run: every string of each message, and each image's bytes and names. */
    private fun messageBytes(run: List<ProjectedMessage>): Long = run.sumOf { message ->
        listOfNotNull(
            message.role, message.toolCallId, message.toolName, message.signature, message.said,
        ).sumOf(::utf8) +
            message.content.utf8ByteSize.toLong() +
            (message.args?.utf8ByteSize?.toLong() ?: 0L) +
            (message.reasoning?.utf8ByteSize?.toLong() ?: 0L) +
            message.additions.sumOf(::utf8) +
            message.images.sumOf { it.size + utf8(it.mediaType) + utf8(it.sourcePath) + utf8(it.detail) }
    }

    private fun utf8(text: String): Long = text.encodeToByteArray().size.toLong()
}

/** What a trimmed message that was only images says in their place (`history.edit STRIP_IMAGES`). */
internal const val IMAGE_OMITTED = "[image omitted]"
