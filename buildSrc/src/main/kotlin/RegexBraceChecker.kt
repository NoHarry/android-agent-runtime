/**
 * Checks production Kotlin/Java regex string literals (`Regex(...)`, `Pattern.compile(...)`, `.toRegex()`) for bare
 * closing braces `}` that compile on the JVM but fail on Android's ICU regex engine.
 */
internal object RegexBraceChecker {
    private val UNICODE_BRACE_ESCAPES = setOf('p', 'P', 'x', 'N')

    fun problems(path: String, text: String, cleanText: String? = null): List<String> {
        val literals = Scanner(text, path.endsWith(".kt"), cleanText).scan()
        return literals.filter { hasBareClosingBrace(it.pattern) }.map { lit ->
            "$path:${lit.line}: unescaped '}' in regex fails on Android ICU; escape it as '\\}'"
        }
    }

    fun hasBareClosingBrace(pattern: String): Boolean {
        var i = 0
        val charClassStarts = ArrayDeque<Int>()
        var inQuoted = false
        while (i < pattern.length) {
            when {
                inQuoted -> if (pattern.startsWith("\\E", i)) { inQuoted = false; i += 2 } else i++
                charClassStarts.isNotEmpty() -> i = stepInCharClass(pattern, i, charClassStarts) { inQuoted = true }
                pattern[i] == '\\' -> i = stepEscape(pattern, i) { inQuoted = true }
                pattern[i] == '[' -> {
                    charClassStarts.addLast(if (pattern.getOrNull(i + 1) == '^') i + 2 else i + 1)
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

    private fun stepInCharClass(
        pattern: String,
        i: Int,
        charClassStarts: ArrayDeque<Int>,
        enterQuoted: () -> Unit,
    ): Int = when {
        pattern[i] == '\\' -> {
            if (pattern.getOrNull(i + 1) == 'Q') enterQuoted()
            i + 2
        }
        pattern[i] == '[' -> {
            charClassStarts.addLast(if (pattern.getOrNull(i + 1) == '^') i + 2 else i + 1)
            i + 1
        }
        pattern[i] == ']' && i > charClassStarts.last() -> {
            charClassStarts.removeLast()
            i + 1
        }
        else -> i + 1
    }

    private fun stepEscape(pattern: String, i: Int, enterQuoted: () -> Unit): Int {
        val next = pattern.getOrNull(i + 1)
        if (next == 'Q') { enterQuoted(); return i + 2 }
        if (next in UNICODE_BRACE_ESCAPES && pattern.getOrNull(i + 2) == '{') {
            val close = pattern.indexOf('}', i + 3)
            return if (close >= 0) close + 1 else i + 2
        }
        return i + 2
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

    private data class RegexLiteral(val pattern: String, val line: Int)

    private class Scanner(private val text: String, private val isKotlin: Boolean, cleanText: String?) {
        private var i = 0
        private var line = 1

        private val found = mutableListOf<RegexLiteral>()
        private val code by lazy { cleanText ?: SourceSanitizer.sanitize(text, isKotlin) }
        private val interpolationEnds = mutableMapOf<Int, Int>()

        fun scan(): List<RegexLiteral> {
            scanCode(0)
            return found
        }

        private fun scanCode(initialDepth: Int) {
            var depth = initialDepth
            var prevWord = ""
            var afterPatternDot = false
            var prevCanCall = false
            while (i < text.length) {
                skipTrivia()
                if (i >= text.length) break
                val ch = text[i]
                if (depth > 0 && ch == '{') depth++
                if (depth > 0 && ch == '}' && --depth == 0) { advance(1); return }
                when {
                    ch == '\'' -> { skipCharLiteral(); prevWord = ""; afterPatternDot = false; prevCanCall = false }
                    ch == '"' -> {
                        val expr = parseStringAtom()
                        if (expr != null && consumeToRegexCall()) found += expr
                        prevWord = ""; afterPatternDot = false; prevCanCall = false
                    }
                    ch == '(' -> {
                        val hit = if (!prevCanCall) tryParenthesizedToRegex() else null
                        if (hit != null) found += hit else advance(1)
                        prevWord = ""; afterPatternDot = false; prevCanCall = false
                    }
                    isIdentStart(ch) -> {
                        val ident = readIdent()
                        val isRegexCtor = ident == "Regex" && prevWord !in DECL_KEYWORDS
                        val isPatternCompile = ident == "compile" && afterPatternDot
                        if (isRegexCtor || isPatternCompile) extractCallRegexLiteral()?.let { found += it }
                        afterPatternDot = ident == "Pattern" && peekDot()
                        prevWord = ident
                        prevCanCall = ident !in VALUE_PREFIX_KEYWORDS
                    }
                    ch == '@' -> {
                        advance(1)
                        val labeledReturn = prevWord in VALUE_PREFIX_KEYWORDS
                        if (i < text.length && isIdentStart(text[i])) readIdent()
                        prevWord = ""; afterPatternDot = false; prevCanCall = !labeledReturn
                    }
                    ch == '.' -> { advance(1); prevWord = ""; prevCanCall = false }
                    else -> { advance(1); prevWord = ""; afterPatternDot = false; prevCanCall = ch in ")]>" }
                }
            }
        }

        private fun tryParenthesizedToRegex(): RegexLiteral? {
            val savedI = i
            val savedLine = line
            // A postfix call binds to just one atom. Only parentheses can group a sum as the receiver.
            val expr = parseStringAtom()
            if (expr != null && consumeToRegexCall()) return expr
            i = savedI
            line = savedLine
            return null
        }

        private fun extractCallRegexLiteral(): RegexLiteral? {
            skipTrivia()
            if (text.getOrNull(i) != '(') return null
            val open = i
            val openLine = line
            val args = callArguments(open)
            val pattern = args.firstOrNull { argumentName(it.first) == "pattern" }
                ?: args.firstOrNull()?.takeIf { argumentName(it.first) == null }
                ?: return null
            if (args.any { it != pattern && usesLiteral(it) }) return null
            advance(pattern.first - i)
            skipArgumentName("pattern")
            skipTrivia()
            val expr = parseStringExpression()
            skipTrivia()
            val complete = i == pattern.last + 1
            // The regular scan must visit executable expressions in the other arguments too.
            i = open
            line = openLine
            return expr.takeIf { complete }
        }

        /** Split only at top-level commas. The sanitizer preserves offsets and groups string templates. */
        private fun callArguments(open: Int): List<IntRange> {
            val args = mutableListOf<IntRange>()
            var start = open + 1
            var depth = 0
            for (idx in start until code.length) {
                when (code[idx]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> {
                        if (depth == 0) {
                            args += start until idx
                            return args
                        }
                        depth--
                    }
                    ',' -> if (depth == 0) {
                        args += start until idx
                        start = idx + 1
                    }
                }
            }
            return emptyList()
        }

        private fun argumentName(start: Int): String? =
            if (isKotlin) NAMED_ARGUMENT.matchAt(code, start)?.groupValues?.get(1) else null

        private fun skipArgumentName(name: String) {
            if (!isKotlin) return
            val match = NAMED_ARGUMENT.matchAt(code, i) ?: return
            if (match.groupValues[1] == name) advance(match.value.length)
        }

        private fun usesLiteral(arg: IntRange): Boolean {
            val expr = code.substring(arg)
            return LITERAL_FLAG.findAll(expr).any { match -> isPositiveLiteral(expr, match.range.first, match.range.last + 1) }
        }

        private fun isPositiveLiteral(expr: String, start: Int, end: Int): Boolean {
            if (INVERTED_SUFFIX.matchAt(expr, end) != null) return false
            var pos = skipQualifierBackwards(expr, start)
            while (pos > 0) {
                val trimmed = expr.substring(0, pos).trimEnd()
                if (trimmed.isEmpty()) return true
                val last = trimmed.last()
                if (last == '-' || last == '~') return false
                if (NEGATING_CALL_SUFFIX.containsMatchIn(trimmed)) return false
                if (last == '(') {
                    val beforeParen = trimmed.dropLast(1).trimEnd()
                    if (NEGATING_CALL_NAME.containsMatchIn(beforeParen)) return false
                    if (COLLECTION_WRAPPER_NAME.containsMatchIn(beforeParen)) {
                        pos = COLLECTION_WRAPPER_NAME.find(beforeParen)!!.range.first
                        continue
                    }
                    pos = beforeParen.length
                    continue
                }
                return true
            }
            return true
        }

        private fun skipQualifierBackwards(expr: String, start: Int): Int {
            var pos = start
            while (pos > 0) {
                val head = expr.substring(0, pos).trimEnd()
                if (!head.endsWith('.')) return head.length
                val beforeDot = head.dropLast(1).trimEnd()
                val segStart = beforeDot.indexOfLast { !it.isLetterOrDigit() && it != '_' } + 1
                pos = segStart
            }
            return 0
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
            return callArguments(i).none(::usesLiteral)
        }

        private fun parseStringExpression(): RegexLiteral? {
            val first = parseStringAtom() ?: return null
            val combined = StringBuilder(first.pattern)
            while (true) {
                val savedI = i
                val savedLine = line
                skipTrivia()
                if (i < text.length && text[i] == '+') {
                    advance(1)
                    skipTrivia()
                    val next = parseStringAtom()
                    if (next != null) { combined.append(next.pattern); continue }
                }
                i = savedI
                line = savedLine
                break
            }
            return RegexLiteral(applyStringSuffixes(combined.toString()), first.line)
        }

        private fun parseStringAtom(): RegexLiteral? {
            if (i >= text.length) return null
            if (text[i] == '(') {
                val savedI = i
                val savedLine = line
                advance(1)
                skipTrivia()
                val inner = parseStringExpression()
                skipTrivia()
                if (inner != null && i < text.length && text[i] == ')') {
                    advance(1)
                    return RegexLiteral(applyStringSuffixes(inner.pattern), inner.line)
                }
                i = savedI
                line = savedLine
                return null
            }
            val lit = parseSingleString() ?: return null
            return RegexLiteral(applyStringSuffixes(lit.pattern), lit.line)
        }

        private fun applyStringSuffixes(initial: String): String {
            var value = initial
            while (true) {
                val savedI = i
                val savedLine = line
                skipTrivia()
                val transformed = tryTrimCall(value)
                if (transformed != null) {
                    value = transformed
                } else {
                    i = savedI
                    line = savedLine
                    return value
                }
            }
        }

        private fun tryTrimCall(value: String): String? {
            if (text.startsWith(".trimIndent", i) && !isIdentPart(text.getOrNull(i + 11))) {
                advance(11)
                skipTrivia()
                if (consumeEmptyParens()) return value.trimIndent()
                return null
            }
            if (text.startsWith(".trimMargin", i) && !isIdentPart(text.getOrNull(i + 11))) {
                advance(11)
                skipTrivia()
                if (i < text.length && text[i] == '(') {
                    advance(1)
                    skipTrivia()
                    skipArgumentName("marginPrefix")
                    skipTrivia()
                    val prefix = if (text.getOrNull(i) == ')') "|" else parseSingleString()?.pattern
                    skipTrivia()
                    if (text.getOrNull(i) == ',') { advance(1); skipTrivia() }
                    if (!prefix.isNullOrBlank() && text.getOrNull(i) == ')') {
                        advance(1)
                        return value.trimMargin(prefix)
                    }
                }
            }
            return null
        }

        private fun consumeEmptyParens(): Boolean {
            if (i >= text.length || text[i] != '(') return false
            advance(1)
            skipTrivia()
            if (i >= text.length || text[i] != ')') return false
            advance(1)
            return true
        }

        private fun parseSingleString(): RegexLiteral? {
            if (i >= text.length || text[i] != '"') return null
            val startLine = line
            if (text.startsWith("\"\"\"", i)) {
                return if (isKotlin) parseRawString(startLine) else parseJavaTextBlock(startLine)
            }
            return parseNormalString(startLine)
        }

        private fun parseJavaTextBlock(startLine: Int): RegexLiteral {
            val out = StringBuilder()
            advance(3)
            while (i < text.length && (text[i] == ' ' || text[i] == '\t' || text[i] == '\u000C')) advance(1)
            if (text.startsWith("\r\n", i)) advance(2) else if (text.getOrNull(i) == '\n') advance(1)
            while (i < text.length) {
                when {
                    text.startsWith("\"\"\"", i) -> { advance(3); return RegexLiteral(out.toString(), startLine) }
                    text[i] == '\\' -> {
                        if (text.startsWith("\\\r\n", i)) advance(3)
                        else if (text.startsWith("\\\n", i)) advance(2)
                        else if (text.startsWith("\\s", i)) { out.append(' '); advance(2) }
                        else consumeNormalEscape(out)
                    }
                    else -> { out.append(text[i]); advance(1) }
                }
            }
            return RegexLiteral(out.toString(), startLine)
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
            out.append(when (next) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; 'b' -> '\b'; else -> next })
            advance(2)
        }

        private fun consumeKotlinDollar(out: StringBuilder) {
            val next = text.getOrNull(i + 1)
            when {
                next == '{' -> { scanInterpolation(); out.append('0') }
                next != null && isIdentStart(next) -> {
                    advance(2)
                    while (i < text.length && isIdentPart(text[i])) advance(1)
                    out.append('0')
                }
                else -> { out.append('$'); advance(1) }
            }
        }

        private fun scanInterpolation() {
            // Parenthesized receivers and call arguments can be probed repeatedly. Report each template once.
            val start = i
            val end = interpolationEnds[start]
            if (end != null) {
                advance(end - start)
                return
            }
            advance(2)
            scanCode(1)
            interpolationEnds[start] = i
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
            val VALUE_PREFIX_KEYWORDS = setOf("return", "throw", "in", "is", "as", "else", "do", "try")
            val NAMED_ARGUMENT = Regex("""\s*(\w+)\s*=(?!=)""")
            val LITERAL_FLAG = Regex("""\bLITERAL\b""")
            val INVERTED_SUFFIX = Regex("""\s*\.\s*inv\s*\(\s*\)""")
            val NEGATING_CALL_SUFFIX = Regex("""\.\s*(?:minus|minusElement|remove|filterNot)\s*\($""")
            val NEGATING_CALL_NAME = Regex("""(?:^|[.\s])(?:minus|minusElement|remove|filterNot)$""")
            val COLLECTION_WRAPPER_NAME = Regex("""\b(?:setOf|mutableSetOf|linkedSetOf|hashSetOf|enumSetOf|listOf)\s*$""")
        }
    }
}
