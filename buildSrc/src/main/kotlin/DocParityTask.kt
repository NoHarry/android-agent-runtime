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
        private val INCLUDE_PROJECT = Regex("""\binclude\s*\(\s*"([^"]+)"\s*\)""")
        private val HISTORICAL_MARKER = Regex(
            """\b(?:absorbed|retired|historical|previously|removed|replaced|legacy)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val PATHS_BLOCK_START = Regex("""^\s*paths\s*=\s*\[(.*)$""")
        private val TOML_STRING = Regex("""'''([^']*)'''|"((?:\\.|[^"\\])*)"|'([^']*)'""")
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
                if (!file.isFile) {
                    problems += "$rel: active doc does not exist"
                } else {
                    problems += markdownLinkProblems(root, rel, file.readText())
                }
            }
            retiredPathDocs.forEach { rel ->
                val file = File(root, rel)
                if (file.isFile) problems += retiredPathProblems(rel, file.readText())
            }
            if (settingsFile.isFile && agentsFile.isFile) {
                problems += settingsParityProblems(root, settingsFile.readText(), agentsFile.readText())
            }
            if (gitleaksFile.isFile) {
                val repoFiles = collectRepoFiles(root)
                problems += gitleaksPathProblems(repoFiles, gitleaksFile.readText())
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
            val included = INCLUDE_PROJECT.findAll(settingsText).map { it.groupValues[1] }.distinct().toList()
            included.forEach { projectPath ->
                val relDir = projectPath.trimStart(':').replace(':', '/')
                if (!File(root, relDir).isDirectory) {
                    problems += "settings.gradle.kts: included project '$projectPath' directory '$relDir' does not exist"
                }
                val leaf = projectPath.substringAfterLast(':')
                val leafPattern = Regex("""(?<![A-Za-z0-9_-])${Regex.escape(leaf)}(?![A-Za-z0-9_-])""")
                if (relDir !in agentsText && !leafPattern.containsMatchIn(agentsText)) {
                    problems += "AGENTS.md: missing included Gradle subproject '$projectPath' from settings.gradle.kts"
                }
            }
            return problems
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

        internal fun extractGitleaksPathRegexes(gitleaksText: String): List<Pair<Int, String>> {
            val entries = mutableListOf<Pair<Int, String>>()
            var inPaths = false
            gitleaksText.reader().readLines().forEachIndexed { index, rawLine ->
                val lineNo = index + 1
                val stripped = stripTomlComment(rawLine)
                val body = if (!inPaths) {
                    val m = PATHS_BLOCK_START.matchEntire(stripped) ?: return@forEachIndexed
                    inPaths = true
                    m.groupValues[1]
                } else {
                    stripped
                }
                val closeIdx = body.indexOf(']')
                val segment = if (closeIdx >= 0) {
                    inPaths = false
                    body.substring(0, closeIdx)
                } else {
                    body
                }
                TOML_STRING.findAll(segment).forEach { match ->
                    val value = match.groupValues[1].ifEmpty { match.groupValues[2].ifEmpty { match.groupValues[3] } }
                    if (value.isNotEmpty()) entries += lineNo to value
                }
            }
            return entries
        }

        private fun stripTomlComment(line: String): String {
            var inSingle = false
            var inDouble = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    inSingle -> if (ch == '\'') inSingle = false
                    inDouble -> if (ch == '\\' && i + 1 < line.length) i++ else if (ch == '"') inDouble = false
                    ch == '\'' -> inSingle = true
                    ch == '"' -> inDouble = true
                    ch == '#' -> return line.substring(0, i)
                }
                i++
            }
            return line
        }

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
