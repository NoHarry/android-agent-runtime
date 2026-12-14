@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.log.LegacyDataCleanup
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File

/**
 * App-server bridge for one-time, crash-resumable, symlink-safe deletion of pre-0.6 conversation files on upgrade (D2, V1).
 * Failures during cleanup or marker persistence are caught and never prevent or close the conversation store.
 */
@InternalAgentRuntimeApi
object AppServerLegacyCleanup {
    /** Records best-effort completion metadata in `log.db` without ever throwing or closing the store (V1). */
    fun markDoneBestEffort(runtime: AgentRuntime) {
        val owner = runtime as? DefaultThreadRuntime ?: return
        runCatching { LegacyDataCleanup.markDoneBestEffort(owner.logs.logs, LegacyDataCleanup.APP_CLEANUP_KEY) }
    }

    /** Direct symlink-safe deletion helper for explicit cleanup targets. */
    fun deleteSafely(path: File, base: File? = null): Boolean = try {
        LegacyDataCleanup.deleteSafely(path.toPath(), base?.toPath())
    } catch (_: Exception) {
        false
    }
}
