import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * The repository's source rules: a file has at most [MAX_FILE_LINES] lines, a function spans at most
 * [MAX_FUNCTION_LINES], and nothing prints straight to stdout. A function is found the way the project always
 * measured it: a declaration line that opens a brace, through the line that closes it.
 */
abstract class SourceRulesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    init {
        group = "verification"
        description = "Files at most $MAX_FILE_LINES lines, functions at most $MAX_FUNCTION_LINES, no printing to stdout."
    }

    @TaskAction
    fun check() {
        val root = rootDirectory.get().asFile
        val problems = sources.files.sortedBy { it.path }.flatMap { problemsIn(it, it.relativeTo(root).path) }
        if (problems.isNotEmpty()) {
            throw GradleException("Source rules failed:\n" + problems.joinToString("\n"))
        }
    }

    private fun problemsIn(file: File, path: String): List<String> {
        val lines = file.readLines()
        val problems = mutableListOf<String>()
        problems += ConversationFileRules.problems(path.replace(File.separatorChar, '/'), lines.joinToString("\n"))
        if (lines.size > MAX_FILE_LINES) problems += "$path: ${lines.size} lines, above $MAX_FILE_LINES"
        lines.forEachIndexed { index, line ->
            if (STDOUT.containsMatchIn(line)) problems += "$path:${index + 1}: use a logger or trace event, not stdout"
        }
        functionsIn(lines, file.extension).forEach { (name, start, end) ->
            val span = end - start + 1
            if (span > MAX_FUNCTION_LINES) problems += "$path:$start: function $name spans $span lines, above $MAX_FUNCTION_LINES"
        }
        return problems
    }

    private fun functionsIn(lines: List<String>, extension: String): List<Triple<String, Int, Int>> {
        val patterns = if (extension == "java") JAVA_PATTERNS else KOTLIN_PATTERNS
        val clean = sanitizeLines(lines)
        val functions = mutableListOf<Triple<String, Int, Int>>()
        lines.forEachIndexed { index, line ->
            val name = patterns.firstNotNullOfOrNull { it.find(line)?.groupValues?.get(1) }
            if (name == null || '{' !in clean[index]) return@forEachIndexed
            var depth = clean[index].count { it == '{' } - clean[index].count { it == '}' }
            var end = index + 1
            while (end < lines.size && depth > 0) {
                depth += clean[end].count { it == '{' } - clean[end].count { it == '}' }
                end++
            }
            functions += Triple(name, index + 1, end)
        }
        return functions
    }

    private fun sanitizeLines(lines: List<String>): List<String> {
        var inRaw = false
        var inBlock = false
        return lines.map { line ->
            val out = StringBuilder(line.length)
            var i = 0
            while (i < line.length) {
                when {
                    inRaw -> {
                        val close = line.indexOf("\"\"\"", i)
                        if (close >= 0) {
                            inRaw = false
                            i = close + 3
                            while (i < line.length && line[i] == '"') i++
                        } else {
                            i = line.length
                        }
                    }
                    inBlock -> {
                        val close = line.indexOf("*/", i)
                        if (close >= 0) { inBlock = false; i = close + 2 } else i = line.length
                    }
                    line.startsWith("//", i) -> i = line.length
                    line.startsWith("/*", i) -> { inBlock = true; i += 2 }
                    line.startsWith("\"\"\"", i) -> { inRaw = true; i += 3 }
                    line[i] == '"' || line[i] == '\'' -> {
                        val q = line[i++]
                        while (i < line.length) {
                            if (line[i] == '\\' && i + 1 < line.length) { i += 2; continue }
                            if (line[i] == q) { i++; break }
                            i++
                        }
                    }
                    else -> out.append(line[i++])
                }
            }
            out.toString()
        }
    }

    private companion object {
        const val MAX_FILE_LINES = 1000
        const val MAX_FUNCTION_LINES = 50
        val STDOUT = Regex("""System\.out\.println""")
        val KOTLIN_MODIFIERS = """(?:public|private|protected|internal|open|abstract|final|sealed|companion|expect|actual|suspend|inline|noinline|crossinline|operator|infix|tailrec|override|external|\s)*"""
        val KOTLIN_PATTERNS = listOf(
            Regex("""^\s*${KOTLIN_MODIFIERS}fun\s+(?:<[^>{]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,?.\s]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\("""),
            Regex(
                """^\s*(?!class\b|interface\b|object\b|enum\b|data\b|value\b|sealed\b|annotation\b)""" +
                    """(?:public|private|protected|internal|open|abstract|final|\s)*""" +
                    """(?!class\b|interface\b|object\b|enum\b|data\b|value\b|sealed\b|annotation\b)[A-Za-z_][A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\([^;]*\)\s*\{""",
            ),
        )
        val JAVA_PATTERNS = listOf(
            Regex(
                """^\s*(?:public|private|protected|static|final|abstract|synchronized|native|\s)+""" +
                    """[A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\([^;]*\)\s*\{""",
            ),
        )
    }
}
