@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory

import android.content.Context
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.LogStoreRoots
import cc.noharry.agent.spi.*
import java.io.File
import kotlinx.coroutines.*

// Old fixture call sites name a session; every production-shaped test now writes to the shared root.
internal fun appSessionEventLogRoot(context: Context, @Suppress("UNUSED_PARAMETER") sessionId: String): File = appConversationRoot(context)
internal fun appSessionEventLogRoot(baseRoot: File, @Suppress("UNUSED_PARAMETER") sessionId: String): File = baseRoot
internal fun sessionEventLogBaseRoot(context: Context): File = appConversationRoot(context)
internal fun buildTrajectoryEventLogReader(root: File): AgentRuntime = AgentRuntimeBuilder.create().storage(root).buildStore()

/** Repository fault injection only; the production gateway holds AppConversations for its full lifetime. */
internal fun TrajectoryEventLogGateway(
    baseRoot: () -> File,
    rootForSession: (String) -> File,
    readerFactory: ((File) -> AgentRuntime)? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    storeWaitMillis: Long = LogStoreRoots.WAIT_MILLIS,
): TrajectoryEventLogGateway {
    if (readerFactory == null) return TrajectoryEventLogGateway(AppConversations(baseRoot(), create = { buildTrajectoryEventLogReader(baseRoot()) }), storeWaitMillis = storeWaitMillis)
    return TrajectoryEventLogGateway(object : TrajectoryLogAccess {
        private suspend fun <T> read(id: String, block: suspend (AgentRuntime) -> T): T = withContext(ioDispatcher) {
            val runtime = readerFactory(rootForSession(id))
            try { block(runtime) } finally { runtime.closeAndJoin() }
        }
        override suspend fun query(query: SessionEventQuery) = read(query.threadId) { it.diagnostics.querySessionEvents(query) }
        override suspend fun replay(id: String, turn: String) = read(id) { it.diagnostics.replaySessionEvents(id, turn) }
        override suspend fun health(id: String) = read(id) { it.diagnostics.logStatus(id) }
        override suspend fun delete(id: String) = deleteTreeKeeping(rootForSession(id), emptyList())
        override suspend fun clear() = deleteTreeKeeping(baseRoot(), emptyList())
    })
}
