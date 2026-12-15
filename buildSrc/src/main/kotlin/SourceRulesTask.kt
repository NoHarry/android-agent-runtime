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
 * The repository's source rules: file/function length limits, conversation-log boundaries, stdout prohibition,
 * Android ICU regex bare-brace checks, explicit first-party `providerConcurrency`, global package prefix, and
 * `@InternalAppServerApi` test-only boundaries.
 */
abstract class SourceRulesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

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
        val problems = sources.files.sortedBy { it.path }.flatMap { file ->
            checkSource(file.relativeTo(root).path, file.readText())
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Source rules failed:\n" + problems.joinToString("\n"))
        }
    }

    companion object {
        const val MAX_FILE_LINES = 1000
        const val MAX_FUNCTION_LINES = 50

        private val MAIN_SOURCE_SET = Regex("""(?:^|/)src/(?:main|[a-z][A-Za-z0-9]*Main)/""")
        private val PACKAGE_SCOPE = Regex("""^(?:agent-[^/]+|samples/[^/]+)/src/.+\.(?:kt|java)$""")
        private val PACKAGE_DECL = Regex("""^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;?""")
        private val A2A_VENDORED_PREFIXES = listOf(
            "agent-a2a/src/main/java/org/a2aproject/sdk/",
            "agent-a2a/src/test/java/org/a2aproject/sdk/",
        )
        private val SYSTEM_OUT_PRINTLN = Regex("""\bSystem\.out\.println\b""")
        private val STRICT_SYSTEM_OUT = Regex("""\bSystem\.out\.print(?:ln)?\s*\(""")
        private val BARE_PRINTLN = Regex("""(?<![.\w:])println\s*\(""")
        private val FUN_PRINTLN = Regex("""\bfun\s+println\s*\(""")
        private val INTERNAL_APP_SERVER_API = Regex("""\bInternalAppServerApi\b""")
        private val PROVIDER_TYPES = setOf("ToolProvider", "McpClientProvider", "ModelClient", "ExecEngine")
        private val OVERRIDE_CONCURRENCY = Regex("""\boverride\s+val\s+providerConcurrency\b""")
        private val NAMED_TYPE_DECL = Regex(
            """(?m)^[ \t]*((?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|inner|companion|expect|actual|enum|annotation)\s+)*)(class|object)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        )
        private val ANON_OBJECT_DECL = Regex("""\bobject\s*:""")
        private val UNICODE_BRACE_ESCAPES = setOf('p', 'P', 'x', 'N')
        private val KOTLIN_MODIFIERS =
            """(?:public|private|protected|internal|open|abstract|final|sealed|companion|expect|actual|suspend|inline|noinline|crossinline|operator|infix|tailrec|override|external|\s)*"""
        private val TYPE_DECL_LINE = Regex(
            """^\s*(?:(?:public|private|protected|internal|open|abstract|final|sealed|data|value|inner|companion|expect|actual|enum|annotation)\s+)*(?:class|interface|object)\b""",
        )
        private val KOTLIN_PATTERNS = listOf(
            Regex("""^\s*${KOTLIN_MODIFIERS}fun\s+(?:<[^>{]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,?.\s]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\("""),
            Regex(
                """^\s*(?!class\b|interface\b|object\b|enum\b|data\b|value\b|sealed\b|annotation\b)""" +
                    """(?:public|private|protected|internal|open|abstract|final|\s)*""" +
                    """(?!class\b|interface\b|object\b|enum\b|data\b|value\b|sealed\b|annotation\b)[A-Za-z_][A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\([^;]*\)\s*\{""",
            ),
        )
        private val JAVA_PATTERNS = listOf(
            Regex(
                """^\s*(?:public|private|protected|static|final|abstract|synchronized|native|\s)+""" +
                    """[A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\([^;]*\)\s*\{""",
            ),
        )

        internal fun checkSource(rawPath: String, text: String): List<String> {
            val path = rawPath.replace(File.separatorChar, '/')
            val lines = text.reader().readLines()
            val clean = sanitizeLines(lines)
            val extension = path.substringAfterLast('.', "")
            val problems = mutableListOf<String>()
            problems += ConversationFileRules.problems(path, text)
            if (lines.size > MAX_FILE_LINES) problems += "$path: ${lines.size} lines, above $MAX_FILE_LINES"
            problems += stdoutProblems(path, clean)
            problems += functionLengthProblems(path, lines, clean, extension)
            problems += packagePrefixProblems(path, clean)
            problems += internalAppServerApiProblems(path, clean)
            problems += regexBraceProblems(path, text)
            problems += providerConcurrencyProblems(path, clean)
            return problems
        }

        internal fun isMainSource(path: String): Boolean =
            (path.endsWith(".kt") || path.endsWith(".java")) &&
                !path.startsWith("buildSrc/") &&
                MAIN_SOURCE_SET.containsMatchIn(path)

        internal fun stdoutProblems(path: String, cleanLines: List<String>): List<String> {
            val strict = isMainSource(path) && !path.startsWith("samples/")
            val problems = mutableListOf<String>()
            cleanLines.forEachIndexed { index, line ->
                val hit = if (strict) {
                    STRICT_SYSTEM_OUT.containsMatchIn(line) ||
                        (BARE_PRINTLN.containsMatchIn(line) && !FUN_PRINTLN.containsMatchIn(line))
                } else {
                    SYSTEM_OUT_PRINTLN.containsMatchIn(line)
                }
                if (hit) problems += "$path:${index + 1}: use a logger or trace event, not stdout"
            }
            return problems
        }

        internal fun packagePrefixProblems(path: String, cleanLines: List<String>): List<String> {
            if (!PACKAGE_SCOPE.matches(path)) return emptyList()
            val declared = cleanLines.firstNotNullOfOrNull { PACKAGE_DECL.find(it)?.groupValues?.get(1) }
            val allowedVendored = A2A_VENDORED_PREFIXES.any(path::startsWith)
            val ok = if (allowedVendored) {
                declared == "org.a2aproject.sdk" || declared?.startsWith("org.a2aproject.sdk.") == true
            } else {
                declared == "cc.noharry.agent" || declared?.startsWith("cc.noharry.agent.") == true
            }
            if (ok) return emptyList()
            val expected = if (allowedVendored) "org.a2aproject.sdk.*" else "cc.noharry.agent.*"
            return listOf("$path:1: package '${declared ?: "<missing>"}' must be under $expected")
        }

        internal fun internalAppServerApiProblems(path: String, cleanLines: List<String>): List<String> {
            if (!isMainSource(path) || path.startsWith("agent-app-server/")) return emptyList()
            val problems = mutableListOf<String>()
            cleanLines.forEachIndexed { index, line ->
                if (INTERNAL_APP_SERVER_API.containsMatchIn(line)) {
                    problems += "$path:${index + 1}: @InternalAppServerApi is for other modules' tests only, " +
                        "not main sources outside agent-app-server"
                }
            }
            return problems
        }

        internal fun regexBraceProblems(path: String, text: String): List<String> {
            if (!isMainSource(path)) return emptyList()
            val literals = RegexLiteralScanner(text, isKotlin = path.endsWith(".kt")).scan()
            return literals.filter { hasBareClosingBrace(it.pattern) }.map { lit ->
                "$path:${lit.line}: unescaped '}' in regex fails on Android ICU; escape it as '\\}'"
            }
        }

        internal fun hasBareClosingBrace(pattern: String): Boolean {
            var i = 0
            var inCharClass = false
            var charClassContentStart = 0
            var inQuoted = false
            while (i < pattern.length) {
                when {
                    inQuoted -> if (pattern.startsWith("\\E", i)) { inQuoted = false; i += 2 } else i++
                    inCharClass -> when {
                        pattern[i] == '\\' -> i += 2
                        pattern[i] == ']' && i > charClassContentStart -> { inCharClass = false; i++ }
                        else -> i++
                    }
                    pattern[i] == '\\' -> {
                        val next = pattern.getOrNull(i + 1)
                        if (next == 'Q') { inQuoted = true; i += 2 }
                        else if (next in UNICODE_BRACE_ESCAPES && pattern.getOrNull(i + 2) == '{') {
                            val close = pattern.indexOf('}', i + 3)
                            i = if (close >= 0) close + 1 else i + 2
                        } else i += 2
                    }
                    pattern[i] == '[' -> {
                        inCharClass = true
                        charClassContentStart = if (pattern.getOrNull(i + 1) == '^') i + 2 else i + 1
                        i++
                    }
                    pattern[i] == '{' -> {
                        val quantEnd = quantifierEnd(pattern, i)
                        i = if (quantEnd >= 0) quantEnd else i + 1
                    }
                    pattern[i] == '}' -> return true
                    else -> i++
                }
            }
            return false
        }

        private fun quantifierEnd(pattern: String, openBrace: Int): Int {
            var j = openBrace + 1
            val digitsStart = j
            while (j < pattern.length && pattern[j] in '0'..'9') j++
            if (j == digitsStart) return -1
            if (j < pattern.length && pattern[j] == ',') {
                j++
                while (j < pattern.length && pattern[j] in '0'..'9') j++
            }
            return if (j < pattern.length && pattern[j] == '}') j + 1 else -1
        }

        internal fun providerConcurrencyProblems(path: String, cleanLines: List<String>): List<String> {
            if (!path.startsWith("agent-") || !isMainSource(path) || !path.endsWith(".kt")) return emptyList()
            val cleanText = cleanLines.joinToString("\n")
            if (PROVIDER_TYPES.none { it in cleanText }) return emptyList()
            val problems = mutableListOf<String>()
            NAMED_TYPE_DECL.findAll(cleanText).forEach { match ->
                val modifiers = match.groupValues[1]
                if (Regex("""\b(?:abstract|expect|annotation)\b""").containsMatchIn(modifiers)) return@forEach
                checkProviderDecl(path, cleanText, match.range.first, match.range.last + 1, match.groupValues[2], match.groupValues[3], problems)
            }
            ANON_OBJECT_DECL.findAll(cleanText).forEach { match ->
                checkProviderDecl(path, cleanText, match.range.first, match.range.first + "object".length, "object", "<anonymous>", problems)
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
                val line = cleanText.substring(0, declStart).count { it == '\n' } + 1
                problems += "$path:$line: first-party $kind $name implementing $implemented must declare " +
                    "'override val providerConcurrency' explicitly"
            }
        }

        private fun findTypeHeaderEnd(text: String, start: Int): Int {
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
                    '\n' -> if (paren == 0 && angle == 0) {
                        val next = text.substring(i + 1).trimStart()
                        val prev = text.substring(start, i).trimEnd()
                        if (!next.startsWith(":") && !next.startsWith(",") && !next.startsWith("where ") &&
                            !next.startsWith("{") && !prev.endsWith(":") && !prev.endsWith(",")
                        ) return i
                    }
                }
                i++
            }
            return i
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

        private fun splitTopLevelCommas(text: String): List<String> {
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
            if (trimmed.isEmpty()) return null
            if (Regex("""\bby\b""").containsMatchIn(trimmed)) return null
            val rawType = trimmed.substringBefore('(').substringBefore('<').trim()
            val simpleName = rawType.substringAfterLast('.')
            return simpleName.takeIf { it in PROVIDER_TYPES }
        }

        private fun hasDepthOneOverride(text: String, openBrace: Int): Boolean {
            var depth = 0
            val levelOne = StringBuilder()
            var i = openBrace
            while (i < text.length) {
                val ch = text[i]
                if (ch == '{') {
                    depth++
                } else if (ch == '}') {
                    depth--
                    if (depth == 0) break
                } else if (depth == 1) {
                    levelOne.append(ch)
                }
                i++
            }
            return OVERRIDE_CONCURRENCY.containsMatchIn(levelOne.toString())
        }

        private fun functionLengthProblems(
            path: String,
            lines: List<String>,
            clean: List<String>,
            extension: String,
        ): List<String> {
            val patterns = if (extension == "java") JAVA_PATTERNS else KOTLIN_PATTERNS
            val problems = mutableListOf<String>()
            lines.forEachIndexed { index, line ->
                if (extension != "java" && TYPE_DECL_LINE.containsMatchIn(line)) return@forEachIndexed
                val name = patterns.firstNotNullOfOrNull { it.find(line)?.groupValues?.get(1) }
                if (name == null || '{' !in clean[index]) return@forEachIndexed
                var depth = clean[index].count { it == '{' } - clean[index].count { it == '}' }
                var end = index + 1
                while (end < lines.size && depth > 0) {
                    depth += clean[end].count { it == '{' } - clean[end].count { it == '}' }
                    end++
                }
                val span = end - index
                if (span > MAX_FUNCTION_LINES) {
                    problems += "$path:${index + 1}: function $name spans $span lines, above $MAX_FUNCTION_LINES"
                }
            }
            return problems
        }

        internal fun sanitizeLines(lines: List<String>): List<String> {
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
                            } else i = line.length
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
    }
}

private data class RegexLiteral(val pattern: String, val line: Int)

private class RegexLiteralScanner(private val text: String, private val isKotlin: Boolean) {
    private var i = 0
    private var line = 1

    fun scan(): List<RegexLiteral> {
        val found = mutableListOf<RegexLiteral>()
        var prevWord = ""
        var afterPatternDot = false
        while (i < text.length) {
            skipTrivia()
            if (i >= text.length) break
            val ch = text[i]
            when {
                ch == '\'' -> { skipCharLiteral(); prevWord = ""; afterPatternDot = false }
                ch == '"' -> {
                    val expr = parseStringExpression()
                    if (expr != null && consumeToRegexCall()) found += expr
                    prevWord = ""; afterPatternDot = false
                }
                isIdentStart(ch) -> {
                    val ident = readIdent()
                    val isRegexCtor = ident == "Regex" && prevWord !in DECL_KEYWORDS
                    val isPatternCompile = ident == "compile" && afterPatternDot
                    if (isRegexCtor || isPatternCompile) {
                        extractCallRegexLiteral()?.let { found += it }
                    }
                    afterPatternDot = ident == "Pattern" && peekDot()
                    prevWord = ident
                }
                ch == '.' -> { advance(1); prevWord = "" }
                else -> { advance(1); prevWord = ""; afterPatternDot = false }
            }
        }
        return found
    }

    private fun extractCallRegexLiteral(): RegexLiteral? {
        val savedI = i
        val savedLine = line
        skipTrivia()
        if (i >= text.length || text[i] != '(') { i = savedI; line = savedLine; return null }
        advance(1)
        skipTrivia()
        if (isKotlin && text.startsWith("pattern", i) && !isIdentPart(text.getOrNull(i + 7))) {
            val markI = i
            val markLine = line
            advance(7)
            skipTrivia()
            if (i < text.length && text[i] == '=' && text.getOrNull(i + 1) != '=') {
                advance(1); skipTrivia()
            } else { i = markI; line = markLine }
        }
        val expr = parseStringExpression()
        if (expr == null) { i = savedI; line = savedLine; return null }
        val afterExprI = i
        val afterExprLine = line
        skipTrivia()
        val terminator = text.getOrNull(i)
        val isCompleteArg = terminator == ',' || terminator == ')'
        val literalMode = isCompleteArg && remainingArgsUseLiteral(i)
        i = afterExprI
        line = afterExprLine
        return if (isCompleteArg && !literalMode) expr else null
    }

    private fun consumeToRegexCall(): Boolean {
        val savedI = i
        val savedLine = line
        skipTrivia()
        if (!text.startsWith(".toRegex", i) || isIdentPart(text.getOrNull(i + 8))) {
            i = savedI; line = savedLine; return false
        }
        advance(8)
        skipTrivia()
        if (i >= text.length || text[i] != '(') { i = savedI; line = savedLine; return false }
        return !remainingArgsUseLiteral(i + 1)
    }

    private fun remainingArgsUseLiteral(from: Int): Boolean {
        var idx = from
        var depth = 1
        val tail = StringBuilder()
        while (idx < text.length && depth > 0) {
            when (text[idx]) {
                '(' -> { depth++; tail.append('('); idx++ }
                ')' -> { depth--; if (depth > 0) tail.append(')'); idx++ }
                '"' -> { idx = skipAnyStringIndex(idx) }
                else -> { tail.append(text[idx]); idx++ }
            }
        }
        return LITERAL_FLAG.containsMatchIn(tail.toString())
    }

    private fun skipAnyStringIndex(start: Int): Int {
        if (isKotlin && text.startsWith("\"\"\"", start)) {
            val close = text.indexOf("\"\"\"", start + 3)
            return if (close < 0) text.length else close + 3
        }
        var idx = start + 1
        while (idx < text.length) {
            if (text[idx] == '\\') idx += 2
            else if (text[idx] == '"') return idx + 1
            else idx++
        }
        return idx
    }

    private fun parseStringExpression(): RegexLiteral? {
        val first = parseSingleString() ?: return null
        val combined = StringBuilder(first.pattern)
        while (true) {
            val savedI = i
            val savedLine = line
            skipTrivia()
            if (i < text.length && text[i] == '+') {
                advance(1)
                skipTrivia()
                val next = parseSingleString()
                if (next != null) {
                    combined.append(next.pattern)
                    continue
                }
            }
            i = savedI
            line = savedLine
            break
        }
        return RegexLiteral(combined.toString(), first.line)
    }

    private fun parseSingleString(): RegexLiteral? {
        if (i >= text.length || text[i] != '"') return null
        val startLine = line
        return if (isKotlin && text.startsWith("\"\"\"", i)) parseRawString(startLine) else parseNormalString(startLine)
    }

    private fun parseRawString(startLine: Int): RegexLiteral {
        val out = StringBuilder()
        advance(3)
        while (i < text.length) {
            if (text.startsWith("\"\"\"", i)) {
                var quotes = 0
                while (i + quotes < text.length && text[i + quotes] == '"') quotes++
                repeat(quotes - 3) { out.append('"') }
                advance(quotes)
                return RegexLiteral(out.toString(), startLine)
            }
            if (text[i] == '$') consumeKotlinDollar(out) else { out.append(text[i]); advance(1) }
        }
        return RegexLiteral(out.toString(), startLine)
    }

    private fun parseNormalString(startLine: Int): RegexLiteral {
        val out = StringBuilder()
        advance(1)
        while (i < text.length) {
            when (val ch = text[i]) {
                '"' -> { advance(1); return RegexLiteral(out.toString(), startLine) }
                '\\' -> consumeNormalEscape(out)
                '$' -> if (isKotlin) consumeKotlinDollar(out) else { out.append('$'); advance(1) }
                else -> { out.append(ch); advance(1) }
            }
        }
        return RegexLiteral(out.toString(), startLine)
    }

    private fun consumeNormalEscape(out: StringBuilder) {
        val next = text.getOrNull(i + 1) ?: run { advance(1); return }
        if (next == 'u' && i + 6 <= text.length) {
            val code = text.substring(i + 2, i + 6).toIntOrNull(16)
            out.append(code?.toChar() ?: '0')
            advance(6)
            return
        }
        val mapped = when (next) {
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'b' -> '\b'
            else -> next
        }
        out.append(mapped)
        advance(2)
    }

    private fun consumeKotlinDollar(out: StringBuilder) {
        val next = text.getOrNull(i + 1)
        when {
            next == '{' -> { skipInterpolation(); out.append('0') }
            next != null && isIdentStart(next) -> {
                advance(2)
                while (i < text.length && isIdentPart(text[i])) advance(1)
                out.append('0')
            }
            else -> { out.append('$'); advance(1) }
        }
    }

    private fun skipInterpolation() {
        advance(2)
        var depth = 1
        while (i < text.length && depth > 0) {
            skipTrivia()
            if (i >= text.length) break
            when (text[i]) {
                '"' -> parseSingleString()
                '\'' -> skipCharLiteral()
                '{' -> { depth++; advance(1) }
                '}' -> { depth--; advance(1) }
                else -> advance(1)
            }
        }
    }

    private fun skipTrivia() {
        while (i < text.length) {
            when {
                text[i].isWhitespace() -> advance(1)
                text.startsWith("//", i) -> while (i < text.length && text[i] != '\n') advance(1)
                text.startsWith("/*", i) -> skipBlockComment()
                else -> return
            }
        }
    }

    private fun skipBlockComment() {
        advance(2)
        var depth = 1
        while (i < text.length && depth > 0) {
            when {
                isKotlin && text.startsWith("/*", i) -> { depth++; advance(2) }
                text.startsWith("*/", i) -> { depth--; advance(2) }
                else -> advance(1)
            }
        }
    }

    private fun skipCharLiteral() {
        advance(1)
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length) advance(2)
            else if (text[i] == '\'') { advance(1); return }
            else advance(1)
        }
    }

    private fun peekDot(): Boolean {
        var idx = i
        while (idx < text.length && text[idx].isWhitespace()) idx++
        return idx < text.length && text[idx] == '.'
    }

    private fun readIdent(): String {
        val start = i
        while (i < text.length && isIdentPart(text[i])) advance(1)
        return text.substring(start, i)
    }

    private fun advance(count: Int) {
        val target = (i + count).coerceAtMost(text.length)
        while (i < target) {
            if (text[i] == '\n') line++
            i++
        }
    }

    private fun isIdentStart(ch: Char): Boolean = ch == '_' || ch.isLetter()

    private fun isIdentPart(ch: Char?): Boolean = ch != null && (ch == '_' || ch.isLetterOrDigit())

    private companion object {
        val DECL_KEYWORDS = setOf("fun", "class", "interface", "object", "typealias")
        val LITERAL_FLAG = Regex("""\bLITERAL\b""")
    }
}
