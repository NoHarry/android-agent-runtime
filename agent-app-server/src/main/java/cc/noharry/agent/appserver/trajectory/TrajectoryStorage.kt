@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import android.util.Log
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.log.LogStoreRoots
import cc.noharry.agent.spi.*
import java.io.File

/** Only the importer and clear know the old per-conversation directory. */
internal const val DEBUG_SESSION_EVENT_LOG_ROOT_DIR = "debug-session-event-log"

internal class TrajectoryEventLogFailure(val reasonCode: String, override val cause: Throwable? = null) : Exception(reasonCode, cause)

internal object TrajectoryEventLogReason {
    const val READER_BUILD_FAILED = "reader_build_failed"
    const val QUERY_FAILED = "query_failed"
    const val REPLAY_FAILED = "replay_failed"
    const val HEALTH_FAILED = "health_failed"
    const val DELETE_FAILED = "delete_failed"
}

internal const val TRAJECTORY_LOG_TAG = "DebugTrajectory"

/** Reads the same long-lived store as every writer; no reader runtime, per-session root, read slots or wipe barrier. */
internal class TrajectoryEventLogGateway(
    private val access: TrajectoryLogAccess,
) {
    constructor(store: AppConversations, closeStore: suspend () -> Unit = { store.closeAndJoin() }, storeWaitMillis: Long = LogStoreRoots.WAIT_MILLIS) :
        this(ConversationTrajectoryAccess(store, closeStore, storeWaitMillis))

    suspend fun replay(sessionId: String, runId: String): List<SessionEvent> = guarded(TrajectoryEventLogReason.REPLAY_FAILED) { access.replay(sessionId, runId) }
    suspend fun query(query: SessionEventQuery): List<SessionEvent> = guarded(TrajectoryEventLogReason.QUERY_FAILED) { access.query(query) }
    suspend fun health(sessionId: String, @Suppress("UNUSED_PARAMETER") runId: String): ThreadLogStatus =
        guarded(TrajectoryEventLogReason.HEALTH_FAILED) { access.health(sessionId) }
    suspend fun deleteSessionRoot(sessionId: String): Boolean = guarded(TrajectoryEventLogReason.DELETE_FAILED) { access.delete(sessionId) }
    suspend fun deleteAllRoots(): Boolean = guarded(TrajectoryEventLogReason.DELETE_FAILED) { access.clear() }

    private suspend fun <T> guarded(reason: String, block: suspend () -> T): T = try { block() } catch (failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (failure is TrajectoryEventLogFailure) throw failure
        runCatching { Log.w(TRAJECTORY_LOG_TAG, "Conversation log $reason", failure) }
        throw TrajectoryEventLogFailure(reason, failure)
    }
}

/** A narrow seam lets repository tests inject failures without constructing a runtime for every read. */
internal interface TrajectoryLogAccess {
    suspend fun query(query: SessionEventQuery): List<SessionEvent>
    suspend fun replay(id: String, turn: String): List<SessionEvent>
    suspend fun health(id: String): ThreadLogStatus
    suspend fun delete(id: String): Boolean
    suspend fun clear(): Boolean
}

private class ConversationTrajectoryAccess(
    private val store: AppConversations,
    private val closeStore: suspend () -> Unit,
    private val waitMillis: Long,
) : TrajectoryLogAccess {
    override suspend fun query(query: SessionEventQuery) = store.query(query)
    override suspend fun replay(id: String, turn: String) = store.replay(id, turn)
    override suspend fun health(id: String) = store.logStatus(id)
    override suspend fun delete(id: String): Boolean { store.deleteThread(id); return !store.logStatus(id).exists }
    override suspend fun clear(): Boolean {
        closeStore()
        return deleteTreeKeeping(store.root, LogStoreRoots.awaitClosed(store.root, waitMillis))
    }
}

/** Deletes the host's target, keeping a root any other runtime still owns and its ancestors. */
internal fun deleteTreeKeeping(target: File, busy: List<File>): Boolean {
    if (!target.exists()) return true
    val path = target.canonicalFile.path
    val held = busy.filter { it.path == path || it.path.startsWith(path + File.separator) }
    if (held.isEmpty()) return runCatching { target.deleteRecursively() }.getOrDefault(false) || !target.exists()
    if (held.none { it.path == path }) target.listFiles().orEmpty().forEach { deleteTreeKeeping(it, held) }
    return false
}
