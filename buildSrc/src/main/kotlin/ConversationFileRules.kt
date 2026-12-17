/** Conversation facts belong in `:agent-store`; these source checks prevent legacy file stores or direct SQLite I/O from returning. */
internal object ConversationFileRules {
    fun problems(path: String, text: String): List<String> {
        if (path.startsWith("buildSrc/")) return emptyList() // The checker itself names the forbidden legacy files.
        val match = SOURCE_PATH.find(path) ?: return emptyList()
        val module = match.groupValues[1]
        val sourceSet = match.groupValues[2]
        val relative = match.groupValues[3]
        val testSource = sourceSet == "test" || sourceSet.endsWith("Test") ||
            sourceSet.startsWith("test") && sourceSet.getOrNull(4)?.isUpperCase() == true
        if (testSource || !path.endsWith(".kt") && !path.endsWith(".java")) return emptyList()
        val key = "$module::$relative"
        val namesAllowed = key in nameExceptions
        val ioAllowed = key in ioExceptions
        val protectsIo = protectedPackages.any { it in path } || protectedPrefixes.any { key.startsWith(it) }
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
                protectsIo && !ioAllowed && fileIo.containsMatchIn(line) -> "$path:${index + 1}: conversation I/O must use SessionStore"
                else -> null
            }
        }.toList()
    }

    private val SOURCE_PATH = Regex("""^([^/]+)/src/([^/]+)/(?:kotlin|java)/(.+)$""")
    private val oldNames = listOf("turns.jsonl", "\"meta.json\"", ".history.json", ".thread.json", "loop-history.json",
        "usage-ledger.json", "subagents.jsonl", "a2a-delegations.json")
    private val protectedPackages = listOf(
        "/runtime/log/", "/runtime/thread/", "/runtime/session/", "/runtime/turn/", "/kernel/core/state/",
        "/appserver/session/", "/appserver/usage/", "/appserver/trajectory/", "/appserver/evidence/",
        "/appserver/runtime/", "/appserver/core/", "/appserver/delivery/",
    )
    private val protectedPrefixes = listOf(
        "agent-runtime::cc/noharry/agent/runtime/AppServer",
    )
    private val fileIo = Regex("""\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|PrintWriter|RandomAccessFile|FileChannel|Files|AtomicFile)\b|java\.nio\.file\.\*|java\.sql|android\.database|okio\.FileSystem|FileSystem\.SYSTEM|platform\.posix\.(?:fopen|open|creat|write|read)\b|cnames\.structs\.sqlite3|\bsqlite3_(?:open|open_v2|exec|prepare_v2)\b|(?<!\bfun\s)\b(?:readText|readBytes|readLines|writeText|appendText|writeBytes|appendBytes|inputStream|outputStream|bufferedReader|bufferedWriter|writeReliabilityText|saveFileAtomically|readTextOrNull|readLinesOrEmpty)\b|\.\s*(?:reader|writer|source|sink|appendingSink)\s*\(|::\s*(?:reader|writer|source|sink)\b|kotlin\.io\.(?:reader|writer)\b""")
    private val nameExceptions: Map<String, String> = emptyMap()
    private val ioExceptions: Map<String, String> = emptyMap()
}
