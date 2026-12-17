import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * The repository's source rules: file/function length limits, conversation-log boundaries, stdout prohibition,
 * Android ICU regex bare-brace checks, explicit first-party `providerConcurrency`, global package prefix, and
 * `@InternalAppServerApi` / test-level declaration boundaries.
 */
abstract class SourceRulesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appServerApiLevelsFile: RegularFileProperty

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    init {
        group = "verification"
        description = "Checks file/function sizes, conversation-log boundaries, stdout, ICU regex braces, " +
            "providerConcurrency, package prefix, and @InternalAppServerApi boundaries."
    }

    @TaskAction
    fun check() {
        val root = rootDirectory.get().asFile
        val testSymbols = appServerApiLevelsFile.orNull?.asFile?.takeIf { it.isFile }
            ?.let { parseTestLevelApiSymbols(it.readText()) }
            ?: TestLevelApiSymbols.EMPTY
        val problems = sources.files.sortedBy { it.path }.flatMap { file ->
            checkSource(file.relativeTo(root).path, file.readText(), testSymbols)
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Source rules failed:\n" + problems.joinToString("\n"))
        }
    }

    internal data class TestLevelApiSymbols(
        val topLevelSimpleNames: Set<String>,
        val memberRefs: List<Pair<String, String>>,
    ) {
        companion object {
            val EMPTY = TestLevelApiSymbols(emptySet(), emptyList())
        }
    }

    companion object {
        const val MAX_FILE_LINES = 1000
        const val MAX_FUNCTION_LINES = 50

        private val MAIN_SOURCE_SET = Regex("""(?:^|/)src/(?:main|release|debug|[a-z][A-Za-z0-9]*Main)/""")
        private val PACKAGE_SCOPE = Regex("""^(?:agent-[^/]+|samples/[^/]+)/src/.+\.(?:kt|java)$""")
        private val PACKAGE_LINE = Regex("""^\s*package\s+(.+?)\s*;?\s*$""")
        private val IDENT_SEGMENT = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
        private val A2A_VENDORED_PREFIXES = listOf(
            "agent-a2a/src/main/java/org/a2aproject/sdk/",
            "agent-a2a/src/test/java/org/a2aproject/sdk/",
            "agent-kit/src/jvmAndAndroidMain/java/org/a2aproject/sdk/",
            "agent-kit/src/jvmTest/java/org/a2aproject/sdk/",
        )
        private val SYSTEM_OUT_PRINTLN = Regex("""\bSystem\s*\.\s*out\s*\.\s*println\b""")
        private val STRICT_SYSTEM_OUT = Regex(
            """\bSystem\s*\.\s*out\s*(?:\.\s*print(?:ln|f)?\s*\(|::\s*print(?:ln|f)?\b)""",
        )
        private val STATIC_SYSTEM_OUT_IMPORT = Regex(
            """\bimport\s+static\s+java\s*\.\s*lang\s*\.\s*System\s*\.\s*(?:out|\*)\s*;""",
        )
        private val STRICT_STATIC_OUT = Regex(
            """(?<![.\w])out\s*(?:\.\s*print(?:ln|f)?\s*\(|::\s*print(?:ln|f)?\b)""",
        )
        private val PRINT_ALIAS = Regex("""\bimport\s+kotlin\s*\.\s*io\s*\.\s*print(?:ln)?\s+as\s+(`[^`\n]+`|\w+)""")
        private val STATIC_INSTANCE_IMPORT = Regex("""\bimport\s+static\s+((?:\w+\s*\.\s*)+)(?:INSTANCE|\*)\s*;""")
        private val FUN_PRINT_PREFIX = Regex("""\bfun\s+$""")
        private val INTERNAL_APP_SERVER_API = Regex("""\bInternalAppServerApi\b""")
        private val PROVIDER_TYPES = setOf("ToolProvider", "McpClientProvider", "ModelClient", "ExecEngine")
        private val OVERRIDE_CONCURRENCY = Regex("""\boverride\s+val\s+providerConcurrency\b""")
        private val DELEGATION_START = Regex("""^by\b""")
        private val CONSTRUCTOR_START = Regex("""^(?:(?:public|private|protected|internal)\s+)?constructor\b""")
        private val NAMED_TYPE_DECL = Regex(
            """(?m)^[ \t]*((?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|inner|companion|expect|actual|enum|annotation)\s+)*)(class|object)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        )
        private val ANON_OBJECT_DECL = Regex("""\bobject\s*:""")

        internal fun checkSource(
            rawPath: String,
            text: String,
            testSymbols: TestLevelApiSymbols = TestLevelApiSymbols.EMPTY,
        ): List<String> {
            val path = rawPath.replace(File.separatorChar, '/')
            val isKotlin = !path.endsWith(".java")
            val lines = text.reader().readLines()
            val cleanText = SourceSanitizer.sanitize(text, isKotlin)
            val cleanLines = cleanText.reader().readLines()
            val declarations = SourceSanitizer.withoutAnnotations(cleanText)
            val problems = mutableListOf<String>()
            problems += ConversationFileRules.problems(path, text)
            if (lines.size > MAX_FILE_LINES) problems += "$path: ${lines.size} lines, above $MAX_FILE_LINES"
            problems += stdoutProblems(path, cleanText)
            problems += FunctionLengthChecker.problems(path, declarations, isKotlin)
            problems += packagePrefixProblems(path, cleanLines, isKotlin)
            problems += internalAppServerApiProblems(path, cleanText, testSymbols)
            problems += regexBraceProblems(path, text, cleanText)
            problems += checkProviderDeclarations(path, declarations)
            return problems
        }

        internal fun parseTestLevelApiSymbols(levelsText: String): TestLevelApiSymbols {
            val testFqns = levelsText.reader().readLines()
                .mapNotNull { line ->
                    val parts = line.split(" | ")
                    parts[0].trim().takeIf { parts.size >= 2 && parts[1].trim() == "test" }
                }
                .toSet()
            val topLevel = linkedSetOf<String>()
            val memberRefs = mutableListOf<Pair<String, String>>()
            testFqns.forEach { fqn ->
                val segs = fqn.split('.')
                val capIdx = segs.indexOfFirst { it.firstOrNull()?.isUpperCase() == true }
                if (capIdx < 0) return@forEach
                val topFqn = segs.take(capIdx + 1).joinToString(".")
                if (topFqn == fqn) {
                    topLevel += segs[capIdx]
                } else if (topFqn !in testFqns && capIdx + 1 < segs.size) {
                    memberRefs += topFqn to segs[capIdx + 1]
                }
            }
            return TestLevelApiSymbols(topLevel, memberRefs.distinct())
        }

        internal fun isMainSource(path: String): Boolean =
            (path.endsWith(".kt") || path.endsWith(".java")) &&
                !path.startsWith("buildSrc/") &&
                MAIN_SOURCE_SET.containsMatchIn(path)

        internal fun stdoutProblems(path: String, cleanText: String): List<String> {
            val strict = isMainSource(path) && !path.startsWith("samples/")
            val hitLines = linkedSetOf<Int>()
            val sysPattern = if (strict) STRICT_SYSTEM_OUT else SYSTEM_OUT_PRINTLN
            sysPattern.findAll(cleanText).forEach { match ->
                hitLines += lineNumberAt(cleanText, match.range.first)
            }
            if (strict) {
                if (STATIC_SYSTEM_OUT_IMPORT.containsMatchIn(cleanText)) {
                    STRICT_STATIC_OUT.findAll(cleanText).forEach { match ->
                        hitLines += lineNumberAt(cleanText, match.range.first)
                    }
                }
                if (path.endsWith(".kt") || path.endsWith(".kts")) {
                    kotlinPrintOffsets(cleanText).forEach { hitLines += lineNumberAt(cleanText, it) }
                }
            }
            return hitLines.sorted().map { "$path:$it: use a logger or trace event, not stdout" }
        }

        private fun kotlinPrintOffsets(text: String): Sequence<Int> {
            val aliases = PRINT_ALIAS.findAll(text).map { Regex.escape(it.groupValues[1]) }
            val names = (sequenceOf("print(?:ln)?") + aliases).joinToString("|")
            val call = """(?:kotlin\s*\.\s*io\s*\.\s*)?(?:$names)\s*\("""
            val ref = """::\s*(?:$names)(?!\w)"""
            return Regex("""(?<![.\w:])(?:$ref|$call)""").findAll(text).mapNotNull { match ->
                val prefix = text.substring(0, match.range.first)
                val before = prefix.trimEnd()
                val bound = match.value.startsWith("::") && hasCallableReceiver(prefix.substringAfterLast('\n'))
                match.range.first.takeUnless { bound || before.endsWith('.') || FUN_PRINT_PREFIX.containsMatchIn(prefix) }
            }
        }

        private fun hasCallableReceiver(prefix: String): Boolean {
            val last = prefix.trimEnd().lastOrNull() ?: return false
            if (last in ")]!`") return !prefix.last().isWhitespace()
            if (!last.isLetterOrDigit() && last != '_') return false
            return prefix.trimEnd().takeLastWhile { it.isLetterOrDigit() || it == '_' } !in setOf("return", "else")
        }

        internal fun packagePrefixProblems(path: String, cleanLines: List<String>, isKotlin: Boolean = true): List<String> {
            if (!PACKAGE_SCOPE.matches(path)) return emptyList()
            val rawDeclared = cleanLines.firstNotNullOfOrNull { PACKAGE_LINE.matchEntire(it)?.groupValues?.get(1) }
            val segments = rawDeclared?.let { parsePackageSegments(it, isKotlin) }
            val allowedVendored = A2A_VENDORED_PREFIXES.any(path::startsWith)
            val expectedPrefix = if (allowedVendored) listOf("org", "a2aproject", "sdk") else listOf("cc", "noharry", "agent")
            val ok = segments != null && segments.size >= expectedPrefix.size &&
                segments.take(expectedPrefix.size) == expectedPrefix
            if (ok) return emptyList()
            return listOf("$path:1: package '${rawDeclared ?: "<missing>"}' must be under ${expectedPrefix.joinToString(".")}.*")
        }

        private fun parsePackageSegments(raw: String, isKotlin: Boolean): List<String>? {
            val parts = mutableListOf<String>()
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '`') {
                    if (!isKotlin) return null
                    val close = raw.indexOf('`', i + 1)
                    if (close <= i + 1) return null
                    parts += raw.substring(i + 1, close)
                    i = close + 1
                } else {
                    val start = i
                    while (i < raw.length && raw[i] != '.') i++
                    val seg = raw.substring(start, i)
                    if (!IDENT_SEGMENT.matches(seg)) return null
                    parts += seg
                }
                if (i < raw.length) {
                    if (raw[i] != '.' || i == raw.lastIndex) return null
                    i++
                }
            }
            return parts.takeIf { it.isNotEmpty() }
        }

        internal fun internalAppServerApiProblems(
            path: String,
            cleanText: String,
            testSymbols: TestLevelApiSymbols = TestLevelApiSymbols.EMPTY,
        ): List<String> {
            if (!isMainSource(path) || path.startsWith("agent-app-server/")) return emptyList()
            val problems = mutableListOf<Pair<Int, String>>()
            INTERNAL_APP_SERVER_API.findAll(cleanText).forEach { match ->
                problems += lineNumberAt(cleanText, match.range.first) to
                    "@InternalAppServerApi is for other modules' tests only, not main sources outside agent-app-server"
            }
            testSymbols.topLevelSimpleNames.forEach { symbol ->
                Regex("""\b${Regex.escape(symbol)}\b""").findAll(cleanText).forEach { match ->
                    problems += lineNumberAt(cleanText, match.range.first) to
                        "test-only app-server API '$symbol' (@InternalAppServerApi) must not be referenced in main sources"
                }
            }
            val imports = STATIC_INSTANCE_IMPORT.findAll(cleanText).map {
                it.groupValues[1].filterNot(Char::isWhitespace).removeSuffix(".")
            }.toSet()
            testSymbols.memberRefs.forEach { (ownerFqn, member) ->
                val owner = ownerFqn.substringAfterLast('.')
                val direct = """\b${Regex.escape(owner)}\s*(?:\.\s*INSTANCE\s*)?"""
                val imported = if (ownerFqn in imports) """|(?<![.\w])INSTANCE\s*""" else ""
                val refRegex = Regex("""(?:$direct$imported)(?:\.|::)\s*${Regex.escape(member)}\b""")
                refRegex.findAll(cleanText).forEach { match ->
                    problems += lineNumberAt(cleanText, match.range.first) to
                        "test-only app-server API '$owner.$member' (@InternalAppServerApi) must not be referenced in main sources"
                }
            }
            return problems.distinct().sortedBy { it.first }.map { (line, msg) -> "$path:$line: $msg" }
        }

        internal fun regexBraceProblems(path: String, text: String, cleanText: String? = null): List<String> =
            if (isMainSource(path)) RegexBraceChecker.problems(path, text, cleanText) else emptyList()

        internal fun providerConcurrencyProblems(path: String, cleanText: String): List<String> =
            checkProviderDeclarations(path, SourceSanitizer.withoutAnnotations(cleanText))

        private fun checkProviderDeclarations(path: String, declarations: String): List<String> {
            if (!path.startsWith("agent-") || !isMainSource(path) || !path.endsWith(".kt")) return emptyList()
            if (PROVIDER_TYPES.none { it in declarations }) return emptyList()
            val problems = mutableListOf<String>()
            NAMED_TYPE_DECL.findAll(declarations).forEach { match ->
                val modifiers = match.groupValues[1]
                if (Regex("""\b(?:abstract|expect|annotation)\b""").containsMatchIn(modifiers)) return@forEach
                checkProviderDecl(path, declarations, match.range.first, match.range.last + 1, match.groupValues[2], match.groupValues[3], problems)
            }
            ANON_OBJECT_DECL.findAll(declarations).forEach { match ->
                checkProviderDecl(path, declarations, match.range.first, match.range.first + "object".length, "object", "<anonymous>", problems)
            }
            return problems
        }

        private fun checkProviderDecl(
            path: String,
            cleanText: String,
            declStart: Int,
            afterName: Int,
            kind: String,
            name: String,
            problems: MutableList<String>,
        ) {
            val headerEnd = findTypeHeaderEnd(cleanText, afterName)
            val header = cleanText.substring(declStart, headerEnd)
            val colon = findTopLevelColon(header)
            if (colon < 0) return
            val supers = splitTopLevelCommas(header.substring(colon + 1).substringBefore(" where "))
            val implemented = supers.firstNotNullOfOrNull(::unDelegatedProviderType) ?: return
            val ctorPart = header.substring(0, colon)
            val hasInCtor = OVERRIDE_CONCURRENCY.containsMatchIn(ctorPart)
            val hasInBody = headerEnd < cleanText.length && cleanText[headerEnd] == '{' &&
                hasDepthOneOverride(cleanText, headerEnd)
            if (!hasInCtor && !hasInBody) {
                val line = lineNumberAt(cleanText, declStart)
                problems += "$path:$line: first-party $kind $name implementing $implemented must declare " +
                    "'override val providerConcurrency' explicitly"
            }
        }

        internal fun findTypeHeaderEnd(text: String, start: Int): Int {
            var i = start
            var paren = 0
            var angle = 0
            while (i < text.length) {
                when (text[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || text[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    '{' -> if (paren == 0 && angle == 0) return i
                    '\n' -> if (paren == 0 && angle == 0 && !continuesTypeHeader(text, start, i)) return i
                }
                i++
            }
            return i
        }

        private fun continuesTypeHeader(text: String, start: Int, newlineIdx: Int): Boolean {
            val next = text.substring(newlineIdx + 1).trimStart()
            val prev = text.substring(start, newlineIdx).trimEnd()
            return next.startsWith(":") || next.startsWith(",") || next.startsWith("where ") ||
                next.startsWith("{") || next.startsWith("(") || DELEGATION_START.containsMatchIn(next) ||
                CONSTRUCTOR_START.containsMatchIn(next) ||
                prev.endsWith(":") || prev.endsWith(",") || Regex("""\bby$""").containsMatchIn(prev)
        }

        private fun findTopLevelColon(header: String): Int {
            var paren = 0
            var angle = 0
            for (i in header.indices) {
                when (header[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || header[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    ':' -> if (paren == 0 && angle == 0) return i
                }
            }
            return -1
        }

        internal fun splitTopLevelCommas(text: String): List<String> {
            val parts = mutableListOf<String>()
            var paren = 0
            var angle = 0
            var start = 0
            for (i in text.indices) {
                when (text[i]) {
                    '(' -> paren++
                    ')' -> paren = (paren - 1).coerceAtLeast(0)
                    '<' -> angle++
                    '>' -> if (i == 0 || text[i - 1] != '-') angle = (angle - 1).coerceAtLeast(0)
                    ',' -> if (paren == 0 && angle == 0) {
                        parts += text.substring(start, i)
                        start = i + 1
                    }
                }
            }
            parts += text.substring(start)
            return parts
        }

        private fun unDelegatedProviderType(superEntry: String): String? {
            val trimmed = superEntry.trim()
            if (trimmed.isEmpty() || Regex("""\bby\b""").containsMatchIn(trimmed)) return null
            val rawType = trimmed.substringBefore('(').substringBefore('<').trim()
            val simpleName = rawType.substringAfterLast('.')
            return simpleName.takeIf { it in PROVIDER_TYPES }
        }

        private fun hasDepthOneOverride(text: String, openBrace: Int): Boolean {
            var depth = 0
            val levelOne = StringBuilder()
            var i = openBrace
            while (i < text.length) {
                val ch = text[i++]
                if (ch == '{') depth++
                else if (ch == '}') { if (--depth == 0) break }
                else if (depth == 1) levelOne.append(ch)
            }
            return OVERRIDE_CONCURRENCY.containsMatchIn(levelOne.toString())
        }

        private fun lineNumberAt(text: String, offset: Int): Int =
            text.substring(0, offset.coerceAtMost(text.length)).count { it == '\n' } + 1
    }
}
