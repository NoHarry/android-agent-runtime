import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Verifies documentation and `.gitleaks.toml` parity against the live repository:
 * - relative Markdown links in active docs resolve to existing files on disk;
 * - active docs do not reference deleted/retired paths unless explicitly marked historical/absorbed;
 * - every Gradle subproject included in `settings.gradle.kts` exists on disk and appears in `AGENTS.md`;
 * - every concrete file-path regex in `.gitleaks.toml` matches at least one file in the repository.
 */
abstract class DocParityTask : DefaultTask() {
    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @get:Input
    abstract val activeDocs: ListProperty<String>

    @get:Input
    abstract val retiredPathDocs: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val settingsFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val agentsFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val gitleaksFile: RegularFileProperty

    init {
        group = "verification"
        description = "Checks active doc links, retired-path hygiene, settings/AGENTS.md parity, and .gitleaks.toml paths."
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun check() {
        val root = rootDirectory.get().asFile
        val problems = checkRepo(
            root = root,
            activeDocs = activeDocs.get(),
            retiredPathDocs = retiredPathDocs.get(),
            settingsFile = settingsFile.get().asFile,
            agentsFile = agentsFile.get().asFile,
            gitleaksFile = gitleaksFile.get().asFile,
        )
        if (problems.isNotEmpty()) {
            throw GradleException("Doc parity check failed:\n" + problems.joinToString("\n"))
        }
    }

    companion object {
        private val MD_LINK = Regex("""(?<!!)\[[^\]]*\]\(([^)]+)\)""")
        private val INLINE_CODE = Regex("""`[^`]*`""")
        private val INCLUDE_CALL = Regex("""\binclude\s*\(([^)]*)\)""")
        private val DOUBLE_QUOTED = Regex(""""([^"]+)"""")
        private val HISTORICAL_MARKER = Regex(
            """\b(?:absorbed|retired|historical|previously|removed|replaced|legacy)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val IGNORED_DIRS = setOf(".git", ".gradle", ".kotlin", "build", ".idea")

        internal fun checkRepo(
            root: File,
            activeDocs: List<String>,
            retiredPathDocs: List<String>,
            settingsFile: File,
            agentsFile: File,
            gitleaksFile: File,
        ): List<String> {
            val problems = mutableListOf<String>()
            activeDocs.forEach { rel ->
                val file = File(root, rel)
                if (!file.isFile) problems += "$rel: active doc does not exist"
                else problems += markdownLinkProblems(root, rel, file.readText())
            }
            retiredPathDocs.forEach { rel ->
                val file = File(root, rel)
                if (file.isFile) problems += retiredPathProblems(rel, file.readText())
            }
            if (settingsFile.isFile && agentsFile.isFile) {
                problems += settingsParityProblems(root, settingsFile.readText(), agentsFile.readText())
            }
            if (gitleaksFile.isFile) {
                problems += gitleaksPathProblems(collectRepoFiles(root), gitleaksFile.readText())
            }
            return problems
        }

        internal fun markdownLinkProblems(root: File, docRelPath: String, content: String): List<String> {
            val docDir = File(root, docRelPath).parentFile ?: root
            val problems = mutableListOf<String>()
            var inFence = false
            content.reader().readLines().forEachIndexed { index, rawLine ->
                if (rawLine.trimStart().startsWith("```")) {
                    inFence = !inFence
                    return@forEachIndexed
                }
                if (inFence) return@forEachIndexed
                val line = INLINE_CODE.replace(rawLine, "")
                MD_LINK.findAll(line).forEach { match ->
                    val rawTarget = match.groupValues[1].trim()
                    val clean = extractRelativeLinkTarget(rawTarget) ?: return@forEach
                    val resolved = File(docDir, clean).canonicalFile
                    if (!resolved.exists()) {
                        problems += "$docRelPath:${index + 1}: broken relative Markdown link '$rawTarget' " +
                            "(missing '${resolved.relativeToOrSelf(root.canonicalFile).path.replace(File.separatorChar, '/')}')"
                    }
                }
            }
            return problems
        }

        private fun extractRelativeLinkTarget(rawTarget: String): String? {
            if (rawTarget.isEmpty() || rawTarget.startsWith("#")) return null
            val target = rawTarget.removePrefix("<").substringBefore(">").substringBefore(" ").trim()
            if (target.startsWith("http://") || target.startsWith("https://") || target.startsWith("mailto:")) return null
            val pathOnly = target.substringBefore("#").trim()
            return pathOnly.takeIf { it.isNotEmpty() }
        }

        internal fun retiredPathProblems(docRelPath: String, content: String): List<String> {
            val problems = mutableListOf<String>()
            content.reader().readLines().forEachIndexed { index, line ->
                val lineNo = index + 1
                if ("fixtures/legacy-0.5" in line) {
                    problems += "$docRelPath:$lineNo: references deleted path 'fixtures/legacy-0.5'"
                }
                if ("agent-runtime-android" in line && !HISTORICAL_MARKER.containsMatchIn(line)) {
                    problems += "$docRelPath:$lineNo: references retired module 'agent-runtime-android' " +
                        "without marking it historical/absorbed"
                }
            }
            return problems
        }

        internal fun settingsParityProblems(root: File, settingsText: String, agentsText: String): List<String> {
            val problems = mutableListOf<String>()
            val uncommented = stripKotlinCommentsPreservingStrings(settingsText)
            val included = INCLUDE_CALL.findAll(uncommented)
                .flatMap { call -> DOUBLE_QUOTED.findAll(call.groupValues[1]).map { it.groupValues[1] } }
                .distinct()
                .toList()
            included.forEach { projectPath ->
                val relDir = projectPath.trimStart(':').replace(':', '/')
                if (!File(root, relDir).isDirectory) {
                    problems += "settings.gradle.kts: included project '$projectPath' directory '$relDir' does not exist"
                }
                val leaf = projectPath.substringAfterLast(':')
                val names = listOf(relDir, leaf).distinct().joinToString("|", transform = Regex::escape)
                val mention = Regex("""(?<![\w/-])(?:\./)?(?:$names)(?![\w-])""")
                if (!mention.containsMatchIn(agentsText)) {
                    problems += "AGENTS.md: missing included Gradle subproject '$projectPath' from settings.gradle.kts"
                }
            }
            return problems
        }

        private fun stripKotlinCommentsPreservingStrings(text: String): String {
            val out = StringBuilder(text.length)
            var i = 0
            var blockDepth = 0
            while (i < text.length) {
                when {
                    blockDepth > 0 -> when {
                        text.startsWith("/*", i) -> { blockDepth++; i += 2 }
                        text.startsWith("*/", i) -> { blockDepth--; i += 2 }
                        text[i] == '\n' -> { out.append('\n'); i++ }
                        else -> i++
                    }
                    text.startsWith("//", i) -> while (i < text.length && text[i] != '\n') i++
                    text.startsWith("/*", i) -> { blockDepth = 1; i += 2 }
                    text[i] == '"' -> {
                        out.append(text[i++])
                        while (i < text.length) {
                            val ch = text[i++]
                            out.append(ch)
                            if (ch == '\\' && i < text.length) out.append(text[i++])
                            else if (ch == '"') break
                        }
                    }
                    else -> out.append(text[i++])
                }
            }
            return out.toString()
        }

        internal fun gitleaksPathProblems(repoFiles: List<String>, gitleaksText: String): List<String> {
            val problems = mutableListOf<String>()
            extractGitleaksPathRegexes(gitleaksText).forEach { (lineNo, pattern) ->
                val compiled = runCatching { Regex(pattern) }.getOrElse { err ->
                    problems += ".gitleaks.toml:$lineNo: invalid path regex '$pattern': ${err.message}"
                    return@forEach
                }
                if (repoFiles.none { compiled.containsMatchIn(it) }) {
                    problems += ".gitleaks.toml:$lineNo: allowlist path regex '$pattern' matches no file in repository"
                }
            }
            return problems
        }

        internal fun extractGitleaksPathRegexes(gitleaksText: String): List<Pair<Int, String>> =
            GitleaksPathScanner(gitleaksText).entries()

        private fun collectRepoFiles(root: File): List<String> {
            val files = mutableListOf<String>()
            fun walk(dir: File) {
                dir.listFiles()?.forEach { child ->
                    if (child.isDirectory) {
                        if (child.name !in IGNORED_DIRS) walk(child)
                    } else {
                        files += child.relativeTo(root).path.replace(File.separatorChar, '/')
                    }
                }
            }
            walk(root)
            return files.sorted()
        }
    }
}

/** Read string tokens across the whole TOML document. Only unquoted ']' and '#' end arrays and start comments. */
private class GitleaksPathScanner(input: String) {
    private val text = input.replace("\r\n", "\n")
    private val pathsStart = Regex("""[ \t]*(?:paths|"paths"|'paths')[ \t]*=[ \t]*\[""")
    private var i = 0
    private var line = 1

    fun entries(): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        var inPaths = false
        while (i < text.length) {
            if (!inPaths && (i == 0 || text[i - 1] == '\n')) {
                val start = pathsStart.matchAt(text, i)
                if (start != null) {
                    inPaths = true
                    i = start.range.last + 1
                    continue
                }
            }
            when (text[i]) {
                '#' -> while (i < text.length && text[i] != '\n') i++
                ']' -> { inPaths = false; i++ }
                '\'', '"' -> {
                    val openingLine = line
                    val value = readString()
                    if (inPaths) result += openingLine to value
                }
                else -> takeChar()
            }
        }
        return result
    }

    private fun readString(): String {
        val quote = text[i]
        val triple = quote.toString().repeat(3)
        val multiline = text.startsWith(triple, i)
        val delimiter = if (multiline) triple else quote.toString()
        val value = StringBuilder()
        i += delimiter.length
        if (multiline && text.getOrNull(i) == '\n') takeChar()
        while (i < text.length) {
            when {
                text.startsWith(delimiter, i) -> {
                    i += delimiter.length
                    // A run of four or five quotes includes one or two final content characters.
                    if (multiline) repeat(2) { if (text.getOrNull(i) == quote) value.append(takeChar()) }
                    return value.toString()
                }
                quote == '"' && text[i] == '\\' -> readEscape(value, multiline)
                !multiline && text[i] == '\n' -> error(".gitleaks.toml:$line: unterminated string")
                else -> value.append(takeChar())
            }
        }
        error(".gitleaks.toml:$line: unterminated string")
    }

    private fun readEscape(value: StringBuilder, multiline: Boolean) {
        i++
        if (multiline && text.getOrNull(i)?.isWhitespace() == true) {
            val before = line
            while (text.getOrNull(i)?.isWhitespace() == true) takeChar()
            require(line > before) { ".gitleaks.toml:$line: invalid line continuation" }
            return
        }
        when (val ch = takeChar()) {
            '\\', '"' -> value.append(ch)
            'b' -> value.append('\b')
            't' -> value.append('\t')
            'n' -> value.append('\n')
            'f' -> value.append('\u000C')
            'r' -> value.append('\r')
            'e' -> value.append('\u001B')
            'x', 'u', 'U' -> {
                val end = i + when (ch) { 'x' -> 2; 'u' -> 4; else -> 8 }
                val code = if (end <= text.length) text.substring(i, end).toIntOrNull(16) else null
                require(code != null && code !in 0xD800..0xDFFF && Character.isValidCodePoint(code)) {
                    ".gitleaks.toml:$line: invalid Unicode scalar"
                }
                value.appendCodePoint(code)
                i = end
            }
            else -> error(".gitleaks.toml:$line: invalid string escape '\\$ch'")
        }
    }

    private fun takeChar(): Char = text[i++].also { if (it == '\n') line++ }
}
