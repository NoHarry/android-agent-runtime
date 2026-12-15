/**
 * Checks production Kotlin/Java regex string literals (`Regex(...)`, `Pattern.compile(...)`, `.toRegex()`) for bare
 * closing braces `}` that compile on the JVM but fail on Android's ICU regex engine.
 */
internal object RegexBraceChecker {
    private val UNICODE_BRACE_ESCAPES = setOf('p', 'P', 'x', 'N')

    fun problems(path: String, text: String): List<String> {
        val literals = Scanner(text, isKotlin = path.endsWith(".kt")).scan()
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

    private class Scanner(private val text: String, private val isKotlin: Boolean) {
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
                    ch == '(' -> {
                        tryParenthesizedToRegex()?.let { found += it } ?: advance(1)
                        prevWord = ""; afterPatternDot = false
                    }
                    isIdentStart(ch) -> {
                        val ident = readIdent()
                        val isRegexCtor = ident == "Regex" && prevWord !in DECL_KEYWORDS
                        val isPatternCompile = ident == "compile" && afterPatternDot
                        if (isRegexCtor || isPatternCompile) extractCallRegexLiteral()?.let { found += it }
                        afterPatternDot = ident == "Pattern" && peekDot()
                        prevWord = ident
                    }
                    ch == '.' -> { advance(1); prevWord = "" }
                    else -> { advance(1); prevWord = ""; afterPatternDot = false }
                }
            }
            return found
        }

        private fun tryParenthesizedToRegex(): RegexLiteral? {
            val savedI = i
            val savedLine = line
            val expr = parseStringExpression()
            if (expr != null && consumeToRegexCall()) return expr
            i = savedI
            line = savedLine
            return null
        }

        private fun extractCallRegexLiteral(): RegexLiteral? {
            val savedI = i
            val savedLine = line
            skipTrivia()
            if (i >= text.length || text[i] != '(') { i = savedI; line = savedLine; return null }
            advance(1)
            skipTrivia()
            skipNamedPatternArg()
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

        private fun skipNamedPatternArg() {
            if (!isKotlin || !text.startsWith("pattern", i) || isIdentPart(text.getOrNull(i + 7))) return
            val markI = i
            val markLine = line
            advance(7)
            skipTrivia()
            if (i < text.length && text[i] == '=' && text.getOrNull(i + 1) != '=') {
                advance(1); skipTrivia()
            } else { i = markI; line = markLine }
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
                when {
                    text.startsWith("//", idx) -> while (idx < text.length && text[idx] != '\n') idx++
                    text.startsWith("/*", idx) -> idx = skipBlockCommentIndex(idx)
                    text[idx] == '"' -> idx = skipAnyStringIndex(idx)
                    text[idx] == '\'' -> idx = skipCharIndex(idx)
                    text[idx] == '(' -> { depth++; tail.append('('); idx++ }
                    text[idx] == ')' -> { depth--; if (depth > 0) tail.append(')'); idx++ }
                    else -> { tail.append(text[idx]); idx++ }
                }
            }
            return LITERAL_FLAG.containsMatchIn(tail.toString())
        }

        private fun skipBlockCommentIndex(start: Int): Int {
            var idx = start + 2
            var depth = 1
            while (idx < text.length && depth > 0) {
                when {
                    isKotlin && text.startsWith("/*", idx) -> { depth++; idx += 2 }
                    text.startsWith("*/", idx) -> { depth--; idx += 2 }
                    else -> idx++
                }
            }
            return idx
        }

        private fun skipAnyStringIndex(start: Int): Int {
            if (isKotlin && text.startsWith("\"\"\"", start)) {
                val close = text.indexOf("\"\"\"", start + 3)
                if (close < 0) return text.length
                var idx = close + 3
                while (idx < text.length && text[idx] == '"') idx++
                return idx
            }
            var idx = start + 1
            while (idx < text.length) {
                if (text[idx] == '\\') idx += 2
                else if (text[idx] == '"') return idx + 1
                else idx++
            }
            return idx
        }

        private fun skipCharIndex(start: Int): Int {
            var idx = start + 1
            while (idx < text.length) {
                if (text[idx] == '\\') idx += 2
                else if (text[idx] == '\'') return idx + 1
                else idx++
            }
            return idx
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
                    val prefix = if (i < text.length && text[i] == '"') parseSingleString()?.pattern else "|"
                    skipTrivia()
                    if (prefix != null && i < text.length && text[i] == ')') {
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
            out.append(when (next) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; 'b' -> '\b'; else -> next })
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
}
