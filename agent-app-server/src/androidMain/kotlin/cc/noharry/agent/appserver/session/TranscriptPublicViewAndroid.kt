@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.server.PluginFactRenderers
import java.util.IdentityHashMap

/** Only exact rows from a matching public page or this window's previous rendering can skip the view. */
internal class PublicTranscriptRows {
    private var view: TranscriptView? = null
    private var rows = IdentityHashMap<ConversationItem, ConversationItem>()

    fun of(items: List<ConversationItem>, current: TranscriptView, page: PublicTranscriptPage?): List<ConversationItem> {
        if (view != current) {
            rows.clear()
            view = current
        }
        if (page != null && page.view == current) {
            page.snapshot.items.forEach { row -> if (row.id >= 0) rows[row] = row }
        }
        val next = IdentityHashMap<ConversationItem, ConversationItem>(items.size)
        val shown = items.map { row -> (rows[row] ?: row.publicView(current.text)).also { next[row] = it } }
        rows = next
        return shown
    }
}

/** One page holds an immutable plugin renderer snapshot; the reducer never calls a plugin. */
internal fun transcriptFactViewSnapshot(): TranscriptFactRenderer {
    val plugins = PluginFactRenderers.snapshot()
    return { event, fact ->
        renderTranscriptFact(event, fact).ifEmpty {
            val row = plugins(event, fact)
            if (row == null) emptyList() else listOf(
                if (row.title == null) {
                    ConversationItem.MessageItem(
                        transcriptId(event.seq),
                        row.role,
                        row.text,
                        turnId = fact.about?.turn ?: event.turnId,
                        at = event.recordedAtEpochMillis,
                    )
                } else {
                    ConversationItem.RuntimePhaseItem(
                        transcriptId(event.seq),
                        row.title,
                        row.text,
                        turnId = fact.about?.turn ?: event.turnId,
                        at = event.recordedAtEpochMillis,
                    )
                },
            )
        }
    }
}
