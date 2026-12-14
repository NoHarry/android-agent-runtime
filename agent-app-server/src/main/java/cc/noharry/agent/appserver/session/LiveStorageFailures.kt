package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns this process saw fail live because their log could not be written (N3, P11). When such a log is used again,
 * its repair closes the turn with `PROCESS_ENDED`, "The app stopped before the turn ended.", which is not what
 * happened: the app kept running. The log stays as it is; what is shown for that turn is the storage's failure, as it
 * was shown live. After a restart the log's row shows again, as nothing here remembers the failure.
 */
internal object LiveStorageFailures {
    private const val STORAGE_CODE = "STORAGE_FAILED"
    private const val PROCESS_ENDED = "PROCESS_ENDED:"
    /** By conversation, then turn: a turn id is the caller's to choose, so it names a turn only within its conversation (Q4). */
    private val turns = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    /** [turnId] in [threadId] failed live with [code] and [message]; only the storage's failure is kept. */
    fun record(threadId: String, turnId: String, code: String, message: String) {
        if (code == STORAGE_CODE) turns.getOrPut(threadId) { ConcurrentHashMap() }[turnId] = message
    }

    /** [threadId] was deleted, or everything was cleared (null): nothing of it is kept. */
    fun forget(threadId: String?) { if (threadId == null) turns.clear() else turns.remove(threadId) }

    /** [threadId]'s [items], the repair's ended-turn row of a turn that failed live for the storage shown as that failure. */
    fun shown(threadId: String, items: List<ConversationItem>, view: (String) -> String = patternView): List<ConversationItem> {
        val failed = turns[threadId]?.takeIf { it.isNotEmpty() } ?: return items
        return items.map { item ->
            val message = (item as? ConversationItem.MessageItem)?.takeIf { it.role == TranscriptRole.ERROR && it.content.startsWith(PROCESS_ENDED) }
                ?.turnId?.let(failed::get)
            if (message == null) item else (item as ConversationItem.MessageItem).copy(content = view("$STORAGE_CODE: $message"))
        }
    }
}
