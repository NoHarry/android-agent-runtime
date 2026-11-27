package cc.noharry.agent.appserver.runtime
import android.content.Context
import cc.noharry.agent.appserver.server.ServerFaults
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import cc.noharry.agent.appserver.session.APP_CONVERSATIONS_DIR
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.appConversationClearStagingRoot
import cc.noharry.agent.appserver.session.appConversationRoot
import cc.noharry.agent.appserver.trajectory.DEBUG_SESSION_EVENT_LOG_ROOT_DIR
import cc.noharry.agent.appserver.trajectory.deleteTreeKeeping
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.importPreservedHostData
import cc.noharry.agent.runtime.log.LogStoreRoots
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Deletes the host's **runtime** data only: sessions, generated images, workspace memory/artifacts,
 * and local evidence/logs. Provider and image model API keys and app settings are kept.
 */
internal data class RuntimeDataCleanupResult(
    val deletedPaths: List<String>,
    val failedPaths: List<String>,
) {
    internal val deletedCount: Int get() = deletedPaths.size
    internal val failedCount: Int get() = failedPaths.size
    val ok: Boolean get() = failedPaths.isEmpty()

    internal fun summaryLine(): String =
        when {
            deletedCount == 0 && failedCount == 0 -> "Nothing to clear"
            failedCount == 0 -> "Cleared $deletedCount runtime path${if (deletedCount == 1) "" else "s"}"
            else -> "Cleared $deletedCount path(s); $failedCount failed"
        }
}

/**
 * Wipe targets under [Context.filesDir] plus the no-backup EventLog base root. Safe to call
 * with empty/missing dirs. Does **not** touch provider config, MCP prefs, or SAF tree URI prefs.
 *
 * Callers must stop and join every run and cancel every Trajectory load before calling this;
 * the EventLog roots are deleted as whole host-owned trees, not edited in place.
 */
internal fun clearRuntimeDataOnDisk(context: Context): RuntimeDataCleanupResult {
    val targets = runtimeDataDirs(context.filesDir) +
        runtimeNoBackupDataDirs(context.noBackupFilesDir)
    return clearRuntimeDataDirs(targets)
}

/**
 * Delete each existing path and report outcomes. A storage root under a target with a log store of this process still
 * open on it ([busyUnder]: a connection's runtime that stays open, such as the ACP server's) is kept, and its target
 * reported failed: deleting it would leave the store writing into deleted files (5.6).
 */
@OptIn(InternalAgentRuntimeApi::class)
internal fun clearRuntimeDataDirs(
    targets: List<File>,
    busyUnder: (File) -> List<File> = LogStoreRoots::busyUnder,
): RuntimeDataCleanupResult {
    val deleted = mutableListOf<String>()
    val failed = mutableListOf<String>()
    targets.forEach { target ->
        if (!target.exists()) return@forEach
        val ok = deleteTreeKeeping(target, busyUnder(target))
        if (ok || !target.exists()) {
            deleted += target.name
        } else {
            failed += target.name
        }
    }
    return RuntimeDataCleanupResult(deletedPaths = deleted, failedPaths = failed)
}

internal fun runtimeDataDirs(filesDir: File): List<File> =
    listOf(
        File(filesDir, DEBUG_WORKSPACE_DIR),
        File(filesDir, DEBUG_RUN_EVIDENCE_DIR),
        File(filesDir, MCP_PROGRESSIVE_EVIDENCE_DIR),
        File(filesDir, RUNTIME_DEBUG_LOG_DIR),
        File(filesDir, WEB_SEARCH_EVIDENCE_DIR),
        // The reliability root holds each run's probes, graph and run metadata: runtime data too.
        File(filesDir, AGENT_RELIABILITY_DIR),
        // Pictures the screens show: the picture plugin's, a folder per session (and its settings/adb tests), and
        // delegations' reports, a folder per task.
        File(filesDir, GENERATED_IMAGES_DIR),
    )

/** Runtime data that lives outside `filesDir`: the app-private no-backup EventLog roots. */
internal fun runtimeNoBackupDataDirs(noBackupFilesDir: File): List<File> =
    listOf(File(noBackupFilesDir, cc.noharry.agent.appserver.session.APP_CONVERSATIONS_DIR), File(noBackupFilesDir, DEBUG_SESSION_EVENT_LOG_ROOT_DIR))

// Keep names aligned with the writers that create these directories.
internal const val DEBUG_WORKSPACE_DIR = "runtime-debug-workspace"
/** Reliability root for run.json + probe artifacts (probes.jsonl, run-meta, completeness). */
internal const val AGENT_RELIABILITY_DIR = "agent-reliability"
private const val DEBUG_RUN_EVIDENCE_DIR = "debug-run-evidence"
private const val MCP_PROGRESSIVE_EVIDENCE_DIR = "mcp-progressive-evidence"
private const val RUNTIME_DEBUG_LOG_DIR = "runtime-debug-logs"
private const val WEB_SEARCH_EVIDENCE_DIR = "web-search-evidence"

/** Result of staging plugin-declared preserved host data before "Clear runtime data" replaces `log.db` (D4). */
internal sealed class PreserveStagingResult {
    data object Empty : PreserveStagingResult()
    data class Staged(val dir: File) : PreserveStagingResult()
    /** [storage]: the storage refused it, or had no space left (a staging root that could not even be made). */
    data class Failed(val reason: String, val cause: Throwable, val storage: Boolean = ServerFaults.isStorage(cause)) :
        PreserveStagingResult()
}

/** Test-only override to simulate preserved-host export failures through [RuntimeSession.clearRuntimeData]. */
@OptIn(InternalAgentRuntimeApi::class)
@Volatile
internal var preservedHostExporterOverride: (suspend (Set<String>) -> cc.noharry.agent.runtime.PreservedHostData)? = null

@OptIn(InternalAgentRuntimeApi::class)
internal fun resetPreservedHostExporterOverride() {
    preservedHostExporterOverride = null
}

@OptIn(ExperimentalAgentRuntimeApi::class, InternalAgentRuntimeApi::class)
internal suspend fun stagePreservedHostData(
    app: Context,
    preservedNamespaces: Set<String>,
): PreserveStagingResult = withContext(Dispatchers.IO) {
    if (preservedNamespaces.isEmpty()) return@withContext PreserveStagingResult.Empty
    val root = appConversationRoot(app)
    if (!File(root, "log.db").isFile) return@withContext PreserveStagingResult.Empty
    val exporter: suspend (Set<String>) -> cc.noharry.agent.runtime.PreservedHostData = preservedHostExporterOverride ?: { namespaces ->
        AppConversationStores.forContext(app).exportPreservedHostData(namespaces)
    }
    val preserved = try {
        exporter(preservedNamespaces)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (failure is VirtualMachineError) throw failure
        return@withContext PreserveStagingResult.Failed(
            failure.message ?: failure.javaClass.simpleName,
            failure,
            storage = ServerFaults.isStorage(failure) || ServerFaults.noSpaceAt(root),
        )
    }
    if (preserved.isEmpty) return@withContext PreserveStagingResult.Empty
    val staging = appConversationClearStagingRoot(app)
    try {
        staging.deleteRecursively()
        // A test's storage stands in for this store too: it shares the device's storage with the one it copies from.
        val staged = AgentRuntimeBuilder.create().storage(staging).apply { AppConversationStores.storageForTests?.let(::storageDriver) }
            .buildStore()
        try {
            staged.importPreservedHostData(preserved)
        } finally {
            staged.closeAndJoin()
        }
        PreserveStagingResult.Staged(staging)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        staging.deleteRecursively()
        throw cancelled
    } catch (failure: Throwable) {
        staging.deleteRecursively()
        if (failure is VirtualMachineError) throw failure
        PreserveStagingResult.Failed(
            failure.message ?: failure.javaClass.simpleName,
            failure,
            storage = ServerFaults.isStorage(failure) || ServerFaults.noSpaceAt(root),
        )
    }
}

internal fun finishClearStaging(app: Context, staging: File?, cleared: RuntimeDataCleanupResult) {
    if (staging == null || !staging.exists()) return
    if (APP_CONVERSATIONS_DIR in cleared.failedPaths) {
        staging.deleteRecursively()
        return
    }
    val target = appConversationRoot(app)
    if (target.exists()) target.deleteRecursively()
    if (!staging.renameTo(target)) {
        staging.copyRecursively(target, overwrite = true)
        staging.deleteRecursively()
    }
}
