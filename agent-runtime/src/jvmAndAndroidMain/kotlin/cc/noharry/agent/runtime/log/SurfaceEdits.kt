package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage

/**
 * The `history.edit` that turns part of the history into what a compactor made of it
 * (`docs/design/log-as-source-detail.md` 2.3). Both compactors give back a list of messages for a run of the history:
 * the conversation compactor a checkpoint for the oldest runs, the run's compactor a rewrite of the run's own
 * messages that may fold results, drop some, reorder the rest or summarise them. Any such rewrite is one edit: the
 * nodes between the parts the two lists share at their start and their end are replaced by the messages between.
 */
internal object SurfaceEdits {
    /** [between] for [nodes] that are consecutive in the history. */
    fun between(
        nodes: List<HistoryNode>,
        wanted: List<ModelMessage>,
        origin: MessageOrigin,
        reason: EditReason,
        image: (ModelImage) -> LoggedImage,
    ): HistoryEditRecord? = between(nodes, nodes, wanted, origin, reason, image)

    /**
     * The edit that turns [nodes], a run's nodes in history order among [surface] (the history, or any consecutive part
     * of it holding them), into [wanted]; null when they are the same. The changed middle is replaced (`REPLACE`, with no
     * messages when it is only removed; another run's nodes between those replaced are its `except` and follow the
     * messages), or, when nothing of [nodes] is removed, inserted after the node of [nodes] before it (`INSERT_AFTER`); an
     * insertion before the first node replaces that node by the insertion and itself. A message equal to a replaced node
     * keeps the node's origin; the others take [origin]. [image] names an image as the log stores it
     * (`ThreadLog.putImage`).
     */
    fun between(
        surface: List<HistoryNode>,
        nodes: List<HistoryNode>,
        wanted: List<ModelMessage>,
        origin: MessageOrigin,
        reason: EditReason,
        image: (ModelImage) -> LoggedImage,
    ): HistoryEditRecord? {
        require(nodes.isNotEmpty()) { "An edit changes at least one node." }
        val described = wanted.map { LoggedMessage.of(it, LoggedImage::describe) }
        val current = nodes.map { it.message }
        var start = 0
        while (start < current.size && start < described.size && current[start] == described[start]) start++
        var end = 0
        while (end < current.size - start && end < described.size - start &&
            current[current.size - 1 - end] == described[described.size - 1 - end]
        ) end++
        val removed = nodes.subList(start, nodes.size - end)
        val added = wanted.subList(start, wanted.size - end)
        if (removed.isEmpty() && added.isEmpty()) return null
        val messages = added.map { message ->
            val describedMessage = LoggedMessage.of(message, LoggedImage::describe)
            MessageRecord(removed.firstOrNull { it.message == describedMessage }?.origin ?: origin, LoggedMessage.of(message, image))
        }
        return when {
            removed.isNotEmpty() -> HistoryEditRecord(
                EditOp.REPLACE, removed.first().id, removed.last().id, messages, reason, others(surface, removed),
            )
            start > 0 -> HistoryEditRecord(EditOp.INSERT_AFTER, nodes[start - 1].id, messages = messages, reason = reason)
            else -> HistoryEditRecord(
                EditOp.REPLACE, nodes.first().id, nodes.first().id,
                messages + MessageRecord(nodes.first().origin, nodes.first().message), reason,
            )
        }
    }

    /** The nodes of [surface] between the first and the last of [removed] that are not among them. */
    private fun others(surface: List<HistoryNode>, removed: List<HistoryNode>): List<NodeId> {
        val ids = removed.mapTo(HashSet()) { it.id }
        val first = surface.indexOfFirst { it.id == removed.first().id }
        val last = surface.indexOfFirst { it.id == removed.last().id }
        require(first >= 0 && last >= first) { "The nodes are not in the surface given." }
        return surface.subList(first, last + 1).map { it.id }.filter { it !in ids }
    }
}
