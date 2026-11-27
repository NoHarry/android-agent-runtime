@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.content.Context
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.runtime.appWorkspaceRoot
import cc.noharry.agent.runtime.AppServerLegacyCleanup
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Signature-driven, crash-resumable, symlink-safe deletion of pre-0.6 Bothy/app-server conversation files on upgrade
 * (D2, V1, V2, R6).
 *
 * Completion is recorded in an external sentinel under `noBackupFilesDir` (`app-legacy-cleanup-0.6.done`, surviving
 * Clear runtime data and salvage) plus best-effort `log.db` meta.
 *
 * - Tier 1: unambiguous pre-0.6 paths (including `files/runtime-debug-logs`, `a2a-delegations*.json`, and
 *   `usage-ledger.json.{tmp,corrupt,bak}`) plus unambiguous legacy `plans/plans.json` (JSON `"plans"` array without
 *   numeric `"seq"`). Checked on initial upgrade and on downgrade-then-upgrade.
 * - First-upgrade-only (`workspace/memory/todo`, D16): deleted ONLY once on initial upgrade when no completion
 *   sentinel exists AND other confirmed pre-0.6 signatures are present; never touched once the sentinel is recorded
 *   or on a fresh v0.6 install, because v0.6 models may write under `/memory/` (except `/memory/lessons`).
 * - Tier 2: rebuildable shared caches (`files/drawn-pages`, `cache/image_manager_disk_cache`), cleared ONLY on an
 *   initial empty-store pre-0.6 upgrade BEFORE the external sentinel exists — never after the sentinel is written
 *   (including after Clear runtime data) and never on a non-empty v0.6 store.
 */
internal object AppLegacyCleanup {
    internal const val SENTINEL_FILE = "app-legacy-cleanup-0.6.done"
    private val A2A_DELEGATION_PATTERN = Regex("^a2a-delegations(?:-corrupt)?(?:-[0-9a-fA-F]+)?\\.json$")

    suspend fun clean(context: Context, runtime: AgentRuntime): Boolean {
        return try {
            val app = context.applicationContext
            val files = app.filesDir
            val noBackup = app.noBackupFilesDir
            val cache = app.cacheDir
            val workspace = appWorkspaceRoot(app)
            // Keep the raw non-canonicalized path so a symlinked no_backup/app-server pointing outside is detected
            // by deleteSafely(..., noBackup) instead of being resolved before the ancestor check.
            val conversationRoot = File(noBackup, APP_CONVERSATIONS_DIR)
            val sentinel = File(noBackup, SENTINEL_FILE)
            val sentinelDone = isRegularFileNoFollow(sentinel)

            val unambiguous = unambiguousLegacyTargets(files, noBackup, workspace, conversationRoot)
            val presentUnambiguous = unambiguous.filter { (path, _) -> existsNoFollow(path) }
            val plansFile = File(files, "plans/plans.json")

            // Once the external sentinel is recorded, normal launches short-circuit unless unambiguous pre-0.6
            // Tier-1 files reappeared (downgrade-then-upgrade); Tier-2 caches and storeEmpty heuristics are NEVER run.
            if (sentinelDone) {
                val legacyPlansAfterSentinel = isLegacyPlansFile(
                    plansFile,
                    hasOtherPre06Signature = false,
                    storeEmpty = false,
                )
                if (presentUnambiguous.isEmpty() && !legacyPlansAfterSentinel) {
                    return false
                }
                val targets = ArrayList<Pair<File, File>>(presentUnambiguous.size + 1)
                targets += presentUnambiguous
                if (legacyPlansAfterSentinel) targets += plansFile to files
                return deleteTargets(targets, plansFile)
            }

            val storeEmpty = runCatching { runtime.listThreads().isEmpty() }.getOrDefault(false)
            val legacyPlans = isLegacyPlansFile(
                plansFile,
                hasOtherPre06Signature = presentUnambiguous.isNotEmpty(),
                storeEmpty = storeEmpty,
            )

            val hasPre06Data = presentUnambiguous.isNotEmpty() || legacyPlans
            if (!hasPre06Data) {
                writeSentinelBestEffort(sentinel)
                AppServerLegacyCleanup.markDoneBestEffort(runtime)
                return false
            }

            // Tier 1: unambiguous pre-0.6 artifacts + first-upgrade-only workspace/memory/todo (D16).
            val targets = ArrayList<Pair<File, File>>(presentUnambiguous.size + 4)
            targets += presentUnambiguous
            targets += File(workspace, "memory/todo") to files
            if (legacyPlans) targets += plansFile to files

            // Tier 2: rebuildable shared caches cleared ONLY during an initial empty-store pre-0.6 upgrade.
            if (storeEmpty) {
                targets += File(files, "drawn-pages") to files
                targets += File(cache, "image_manager_disk_cache") to cache
            }

            val allRemoved = deleteTargets(targets, plansFile)
            if (allRemoved) {
                writeSentinelBestEffort(sentinel)
                AppServerLegacyCleanup.markDoneBestEffort(runtime)
            }
            allRemoved
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteTargets(targets: List<Pair<File, File>>, plansFile: File): Boolean =
        targets.fold(true) { ok, (path, base) ->
            // Re-verify plans.json immediately before delete in case PlansPlugin wrote a live v0.6 file concurrently.
            if (path == plansFile && isV06PlansFile(plansFile)) {
                ok
            } else {
                AppServerLegacyCleanup.deleteSafely(path, base) && ok
            }
        }

    /**
     * Paths written ONLY by pre-0.6 builds (0.4.0 / 0.5 / pre-D2 dev archives). v0.6 never writes any of these paths.
     * Note: `conversationRoot` children pair with `noBackup` (when inside `noBackup`) so a symlinked `app-server` dir
     * pointing outside `noBackup` is refused instead of followed.
     */
    internal fun unambiguousLegacyTargets(
        files: File,
        noBackup: File,
        workspace: File,
        conversationRoot: File,
    ): List<Pair<File, File>> {
        val convBase = if (conversationRoot.toPath().toAbsolutePath().normalize()
                .startsWith(noBackup.toPath().toAbsolutePath().normalize())
        ) noBackup else conversationRoot
        val targets = ArrayList<Pair<File, File>>(16)
        targets += File(noBackup, "debug-session-event-log") to noBackup
        targets += File(noBackup, "a2a-delegations.json") to noBackup
        targets += matchingChildren(noBackup, A2A_DELEGATION_PATTERN).map { it to noBackup }
        targets += File(noBackup, "legacy-0.5") to noBackup
        targets += File(workspace, SESSIONS_DIR) to files
        targets += File(files, "runtime-debug-logs") to files
        targets += File(files, "debug-run-evidence") to files
        targets += File(files, "model-usage/usage-ledger.json") to files
        targets += File(files, "model-usage/usage-ledger.json.tmp") to files
        targets += File(files, "model-usage/usage-ledger.json.corrupt") to files
        targets += File(files, "model-usage/usage-ledger.json.bak") to files
        targets += File(files, "model-usage/legacy-0.5") to files
        targets += File(files, "plans/legacy-0.5") to files
        targets += File(conversationRoot, "runtime") to convBase
        targets += File(conversationRoot, "legacy-0.5") to convBase
        return targets.distinctBy { it.first.path }
    }

    private fun existsNoFollow(path: File): Boolean =
        Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isRegularFileNoFollow(path: File): Boolean =
        Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isSymbolicLink(path: File): Boolean =
        Files.isSymbolicLink(path.toPath())

    private fun readRegularTextOrNull(file: File): String? {
        if (!isRegularFileNoFollow(file)) return null
        return runCatching { file.readText() }.getOrNull()
    }

    private fun matchingChildren(dir: File, pattern: Regex): List<File> {
        val path = dir.toPath()
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return runCatching {
            Files.newDirectoryStream(path).use { stream ->
                stream.mapNotNull { entry ->
                    val name = entry.fileName?.toString() ?: return@mapNotNull null
                    if (pattern.matches(name)) entry.toFile() else null
                }.toList()
            }
        }.getOrDefault(emptyList())
    }

    /** True iff [file] is a v0.6 seq-stamped plan cache written by `PlanLedger.cache`. */
    internal fun isV06PlansFile(file: File): Boolean {
        val text = readRegularTextOrNull(file) ?: return false
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return false
        return (root["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull != null
    }

    /**
     * True iff [file] is a pre-0.6 `plans/plans.json` eligible for D2 removal:
     * - Never true for v0.6 seq-stamped `plans.json` (numeric `"seq"` field).
     * - Always true for a JSON object carrying a `"plans"` array without `"seq"`.
     * - During an initial empty-store upgrade with other confirmed pre-0.6 signatures, also true for non-v0.6 `plans.json`.
     */
    internal fun isLegacyPlansFile(file: File, hasOtherPre06Signature: Boolean, storeEmpty: Boolean): Boolean {
        if (!existsNoFollow(file)) return false
        if (isSymbolicLink(file)) return hasOtherPre06Signature && storeEmpty
        val text = readRegularTextOrNull(file) ?: return false
        val parsed = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (parsed != null) {
            val hasV06Seq = (parsed["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull != null
            if (hasV06Seq) return false
            if (parsed["plans"] is JsonArray) return true
        }
        return hasOtherPre06Signature && storeEmpty
    }

    private fun writeSentinelBestEffort(sentinel: File) {
        runCatching {
            if (!isRegularFileNoFollow(sentinel)) {
                sentinel.parentFile?.mkdirs()
                sentinel.writeText("done\n")
            }
        }
    }
}
