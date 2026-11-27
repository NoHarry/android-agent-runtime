package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.StorageMode
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Deletion of pre-0.6 SDK conversation files on upgrade (`docs/design/log-as-source-detail.md` section 8, D2).
 * Deletion is idempotent, crash-resumable (the completion marker commits only once every target is gone), handles
 * downgrade-then-upgrade (re-checking strict SDK 0.5 patterns under [ThreadLogs.root] even when the marker is set),
 * never deletes unrelated host lookalike files, and never follows symbolic links pointing outside the target root.
 */
internal object LegacyDataCleanup {
    const val SDK_CLEANUP_KEY = "legacy-cleanup-0.6"
    const val APP_CLEANUP_KEY = "app-legacy-cleanup-0.6"
    private const val DONE = "done"

    data class Target(
        val path: File,
        val base: File? = null,
        val requireSdkSignature: Boolean = false,
        val pruneEmptyParent: Boolean = false,
    )

    /**
     * Removes strict 0.5 SDK conversation files under [logs.root] (including on downgrade-then-upgrade when
     * [markerKey] is already set) and any eligible [extraTargets]; commits [markerKey] once clean.
     */
    fun cleanRoot(logs: ThreadLogs, extraTargets: List<Target> = emptyList(), markerKey: String = SDK_CLEANUP_KEY): Boolean {
        val root = logs.root ?: return false
        if (logs.mode != StorageMode.WRITER) return false
        val markerDone = logs.storage().meta(markerKey) == DONE
        val sdkFound = if (markerKey == SDK_CLEANUP_KEY) sdkTargets(root) else emptyList()
        val selectedExtras = extraTargets.filter { target ->
            if (target.requireSdkSignature) !markerDone && sdkFound.isNotEmpty()
            else !markerDone || sdkFound.isNotEmpty()
        }
        val targets = buildList {
            addAll(sdkFound)
            addAll(selectedExtras)
        }
        if (markerDone && targets.isEmpty()) return false
        val allRemoved = targets.fold(true) { ok, target ->
            val removed = deleteSafely(target.path.toPath(), target.base?.toPath())
            if (removed && target.pruneEmptyParent) {
                target.path.parentFile?.let { parent ->
                    val parentPath = parent.toPath()
                    if (parentPath != root.toPath() && !Files.isSymbolicLink(parentPath)) {
                        runCatching { Files.deleteIfExists(parentPath) }
                    }
                }
            }
            removed && ok
        }
        if (allRemoved && !markerDone) runCatching { logs.setMeta(markerKey, DONE) }
        return allRemoved
    }

    /** Best-effort marker write in `log.db` meta; never throws or disrupts opening the store (V1). */
    fun markDoneBestEffort(logs: ThreadLogs, markerKey: String = APP_CLEANUP_KEY) {
        if (logs.root == null || logs.mode != StorageMode.WRITER) return
        runCatching {
            if (logs.storage().meta(markerKey) != DONE) logs.setMeta(markerKey, DONE)
        }
    }

    internal fun sdkTargets(root: File): List<Target> {
        val base = root.toPath()
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val found = ArrayList<Target>()
        Files.newDirectoryStream(base).use { stream ->
            for (entry in stream) {
                val name = entry.fileName?.toString() ?: continue
                when {
                    isStrictSdkLegacyFile(name) -> found += Target(entry.toFile(), root)
                    SDK_LEGACY_HEX_DATA.matches(name) -> {
                        if (Files.isSymbolicLink(entry) || isSdkDataDir(entry)) {
                            found += Target(entry.toFile(), root)
                        }
                    }
                    name == "runtime" -> collectSubdirTarget(entry, "runs", root, found)
                    name == "events" -> collectSubdirTarget(entry, "session-events", root, found)
                    name == "legacy-0.5" -> collectLegacy05Targets(entry, root, found)
                }
            }
        }
        return found
    }

    private fun collectSubdirTarget(entry: Path, child: String, root: File, found: MutableList<Target>) {
        if (Files.isSymbolicLink(entry)) {
            found += Target(entry.toFile(), root)
        } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
            val target = entry.resolve(child)
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                found += Target(target.toFile(), root, pruneEmptyParent = true)
            }
        }
    }

    private fun collectLegacy05Targets(entry: Path, root: File, found: MutableList<Target>) {
        if (Files.isSymbolicLink(entry)) {
            found += Target(entry.toFile(), root)
        } else if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(entry).use { sub ->
                for (child in sub) {
                    val childName = child.fileName?.toString() ?: continue
                    if (Files.isSymbolicLink(child) || isLegacy05ArchiveChild(childName, child)) {
                        found += Target(child.toFile(), root, pruneEmptyParent = true)
                    }
                }
            }
        }
    }

    internal fun isSdkLegacyEntry(name: String): Boolean =
        isStrictSdkLegacyFile(name) || SDK_LEGACY_HEX_DATA.matches(name)

    private fun isStrictSdkLegacyFile(name: String): Boolean =
        name in SDK_LEGACY_SQLITE_FILES ||
            SDK_LEGACY_HEX_JSON.matches(name) ||
            SDK_LEGACY_HEX_CORRUPT.matches(name) ||
            SDK_LEGACY_UUID_CORRUPT.matches(name) ||
            SDK_LEGACY_UUID_TMP.matches(name)

    private fun isSdkDataDir(dir: Path): Boolean =
        Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && (
            Files.exists(dir.resolve("turns"), LinkOption.NOFOLLOW_LINKS) ||
                Files.exists(dir.resolve("blobs"), LinkOption.NOFOLLOW_LINKS)
            )

    private fun isLegacy05ArchiveChild(name: String, path: Path): Boolean =
        name.endsWith(".json") ||
            name.endsWith(".jsonl") ||
            isStrictSdkLegacyFile(name) ||
            (SDK_LEGACY_HEX_DATA.matches(name) && isSdkDataDir(path)) ||
            name in setOf("events", "runtime", "runs", "turns", "blobs")

    /**
     * Deletes [target] without following symbolic links. If [base] is provided, refuses to traverse through any
     * symbolic link between [base] and [target]'s parent so an external directory can never be touched.
     * Tolerates OS-level prefix symlinks above [base] (e.g. Android `/data/data` -> `/data/user/0`) when [target]
     * was canonicalized while [base] was not (V1).
     */
    internal fun deleteSafely(target: Path, base: Path? = null): Boolean {
        val normalized = target.toAbsolutePath().normalize()
        if (base != null && hasSymlinkAncestor(normalized, base.toAbsolutePath().normalize())) return false
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) return true
        return try {
            deleteTreeNoFollow(normalized)
        } catch (_: Exception) {
            false
        }
    }

    private fun hasSymlinkAncestor(target: Path, base: Path): Boolean {
        val stop = when {
            target.startsWith(base) -> base
            else -> {
                val realBase = runCatching { base.toRealPath() }.getOrNull() ?: return true
                if (!target.startsWith(realBase)) return true
                realBase
            }
        }
        var cursor = target.parent
        while (cursor != null && cursor != stop && cursor.startsWith(stop)) {
            if (Files.isSymbolicLink(cursor)) return true
            cursor = cursor.parent
        }
        return false
    }

    private fun deleteTreeNoFollow(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
            return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        }
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            var ok = true
            Files.newDirectoryStream(path).use { stream ->
                for (child in stream) {
                    if (!deleteTreeNoFollow(child)) ok = false
                }
            }
            if (!ok) return false
        }
        Files.deleteIfExists(path)
        return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }

    private val SDK_LEGACY_SQLITE_FILES = setOf(
        "runtime-session-store.sqlite",
        "runtime-session-store.sqlite-wal",
        "runtime-session-store.sqlite-shm",
        "runtime-session-store.sqlite-journal",
    )
    private val SDK_LEGACY_HEX_JSON = Regex("^[0-9a-fA-F]{64}\\.(thread|history|attempts)\\.json$")
    private val SDK_LEGACY_HEX_CORRUPT = Regex("^[0-9a-fA-F]{64}\\.history\\.json\\.corrupt$")
    private val SDK_LEGACY_HEX_DATA = Regex("^[0-9a-fA-F]{64}\\.data$")
    private val SDK_LEGACY_UUID_CORRUPT = Regex("^[0-9a-fA-F]{64}\\.history\\.json\\.[0-9a-fA-F-]+\\.corrupt$")
    private val SDK_LEGACY_UUID_TMP = Regex("^\\.[0-9a-fA-F]{64}\\.(thread|history|attempts)\\.json\\.[0-9a-fA-F-]+\\.tmp$")
}
