package cc.noharry.agent.runtime

import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.store.LogStorageDrivers
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelMessage
import java.io.File

/**
 * The model's history of a thread as the log of a storage root holds it (`docs/design/log-as-source-detail.md` 3.3, P1),
 * for a host that builds a runtime per turn and decides the next turn's prompt by what the conversation already carries.
 * The app server's; not for other hosts.
 */
/** @suppress */
@InternalAgentRuntimeApi
object StoredThreadHistory {
    /**
     * [threadId]'s history in the log under [root] (the directory a runtime's `storage(dir)` names), oldest first,
     * images left out; empty when the thread has no log or it cannot be read. Blocks while the store opens: call it off
     * the main thread. It never imports the root's 0.5 files: an import runs only with the root's credential sources
     * named (1.6), which a runtime built on the root has; a thread not imported yet reads as empty. P3 is registered
     * too, so a repair during this read preserves the thread's activity date before a runtime opens it.
     */
    fun messages(root: File, threadId: String): List<ModelMessage> {
        if (threadId.isEmpty() || !root.isDirectory) return emptyList()
        return try {
            ThreadLogs.forRoot(root.canonicalFile, LogStorageDrivers.choose(root, null)).use { lease ->
                lease.logs.register(cc.noharry.agent.runtime.log.projections.ThreadProjection).use {
                    lease.logs.register(HistoryProjection).use {
                        val log = lease.logs.open(threadId) ?: return emptyList()
                        log.read(HistoryProjection) { state -> state.nodes.map { it.textMessage() } }
                    }
                }
            }
        } catch (_: LogFailedException) {
            emptyList()
        }
    }
}
