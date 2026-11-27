/** Conversation facts belong in the log; these source checks prevent the removed file stores from returning. */
internal object ConversationFileRules {
    fun problems(path: String, text: String): List<String> {
        if (path.startsWith("buildSrc/")) return emptyList() // The checker itself names the forbidden legacy files.
        val sourceSet = Regex("""/src/([^/]+)/""").find(path)?.groupValues?.get(1) ?: return emptyList()
        val testSource = sourceSet == "test" || sourceSet.endsWith("Test") ||
            sourceSet.startsWith("test") && sourceSet.getOrNull(4)?.isUpperCase() == true
        if (testSource || !path.endsWith(".kt") && !path.endsWith(".java")) return emptyList()
        val namesAllowed = path in nameExceptions
        val ioAllowed = path in ioExceptions || "/runtime/log/store/" in path
        val protectsIo = protectedPackages.any { it in path } || protectedPrefixes.any { path.startsWith(it) }
        var inComment = false
        return text.lineSequence().mapIndexedNotNull { index, original ->
            var line = original.trim()
            if (inComment) {
                if ("*/" !in line) return@mapIndexedNotNull null
                line = line.substringAfter("*/")
                inComment = false
            }
            if (line.startsWith("/*")) {
                if ("*/" !in line) { inComment = true; return@mapIndexedNotNull null }
                line = line.substringAfter("*/")
            }
            if (line.startsWith("//")) return@mapIndexedNotNull null
            when {
                !namesAllowed && oldNames.any { line.contains(it) } -> "$path:${index + 1}: legacy conversation filename outside an importer"
                protectsIo && !ioAllowed && fileIo.containsMatchIn(line) -> "$path:${index + 1}: conversation I/O must use the log API"
                else -> null
            }
        }.toList()
    }

    private val oldNames = listOf("turns.jsonl", "\"meta.json\"", ".history.json", ".thread.json", "loop-history.json",
        "usage-ledger.json", "subagents.jsonl", "a2a-delegations.json")
    private val protectedPackages = listOf("/runtime/log/", "/runtime/thread/", "/kernel/core/state/",
        "/appserver/session/", "/appserver/usage/", "/appserver/trajectory/", "/appserver/evidence/", "/appserver/runtime/")
    private val protectedPrefixes = listOf(
        // Runtime-side app-server bridge files cannot hold unreviewed file I/O to bypass /appserver/session/ checks (T5).
        "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/AppServer",
    )
    private val fileIo = Regex("""\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|PrintWriter|RandomAccessFile|FileChannel|Files|AtomicFile)\b|java\.nio\.file\.\*|java\.sql|android\.database|\b(?:readText|readBytes|readLines|writeText|appendText|writeBytes|appendBytes|inputStream|outputStream|bufferedReader|bufferedWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty)\b|\.\s*(?:reader|writer)\s*\(|::\s*(?:reader|writer)\b|kotlin\.io\.(?:reader|writer)\b""")
    private val nameExceptions = mapOf(
        // Only the virtual /sessions renderer names turns.jsonl; it never writes a session file.
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/SessionsVfsSource.kt" to "virtual session files",
        // One-time upgrade cleanup deletes pre-0.6 conversation files without reading or importing them.
        "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/LegacyDataCleanup.kt" to "pre-0.6 file cleanup",
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/AppLegacyCleanup.kt" to "pre-0.6 file cleanup",
    )
    private val ioExceptions = mapOf(
        // One-time upgrade cleanup deletes pre-0.6 conversation files symlink-safely without reading them.
        "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/LegacyDataCleanup.kt" to "pre-0.6 file cleanup",
        // App-server upgrade cleanup checks legacy plans.json format, lists a2a-delegations* files, and writes its external sentinel only (D2 / T5).
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/session/AppLegacyCleanup.kt" to "pre-0.6 file cleanup and external sentinel",
        // Shared helpers still serve workspace lessons, schema caches and probe cleanup; never conversation state.
        "agent-runtime/src/main/kotlin/cc/noharry/agent/kernel/core/state/ReliabilityStorageFiles.kt" to "workspace and diagnostic file utilities",
        // Recovery marker/rename protocol belongs to storage recovery, not a second conversation store.
        "agent-runtime/src/main/kotlin/cc/noharry/agent/runtime/log/Salvage.kt" to "storage recovery marker",
        // Prices are user configuration, not recorded usage.
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/usage/UsageStore.kt" to "price settings only",
        // These files read shipped assets or manipulate workspace/cache files; no conversation history is written.
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/runtime/WorkspaceVfs.kt" to "workspace and assets",
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/runtime/WorkspaceContext.kt" to "workspace memory",
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/runtime/ArtifactStore.kt" to "workspace artifact cache",
        "agent-app-server/src/main/java/cc/noharry/agent/appserver/runtime/ScreenFiles.kt" to "legacy image cache read",
    )
}
