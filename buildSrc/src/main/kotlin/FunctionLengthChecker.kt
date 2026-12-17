/** Measure named functions from the declaration through the last line of the body on sanitized source. */
internal object FunctionLengthChecker {
    private val kotlinFunKeyword = Regex("""\bfun\b""")
    private val javaMethod = Regex(
        """(?m)^[ \t]*(?!(?:return|throw|else|new|record|class|interface|enum)\b)""" +
            """(?:(?:public|private|protected|static|final|abstract|synchronized|native|default|strictfp)[ \t]+)*""" +
            """(?!(?:record|class|interface|enum)\b)[\w<][\w.<>\[\], \t?]*[ \t]+(\w+)\s*\(""",
    )
    private val typeDeclaration = Regex("""(?<!:)\b(?:class|interface|object)\s+(`[^`\n]+`|\w+)""")
    private val continuation = Regex("""(?:\?\.|\.|\?:|&&|\|\||(?:else|catch|finally)\b)""")
    private val varargModifier = Regex("""^\s*vararg\s+""")
    private val whitespace = Regex("""\s+""")
    private val throwsStart = Regex("""throws\b""")
    private val javaTypeKeyword = Regex("""\b(?:record|class|interface|enum)\b""")
    private const val LIMIT = SourceRulesTask.MAX_FUNCTION_LINES

    private val legacySpans = FunctionLengthChecker::class.java.getResourceAsStream("/legacy-long-functions.txt")!!
        .bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith('#') }.associate {
                it.substringAfter(' ') to it.substringBefore(' ').toInt()
            }
        }

    private data class FunctionMatch(val start: Int, val openParen: Int, val name: String, val headerText: String)

    fun problems(
        path: String,
        code: String,
        isKotlin: Boolean,
        ratchets: Map<String, Int> = legacySpans,
    ): List<String> {
        val matches = if (isKotlin) kotlinMatches(code) else javaMatches(code)
        return matches.mapNotNull { match ->
            val close = SourceSanitizer.closingParen(code, match.openParen) ?: return@mapNotNull null
            val body = bodyStart(code, close + 1, isKotlin) ?: return@mapNotNull null
            val end = bodyEnd(code, body)
            val span = code.substring(match.start, end).count { it == '\n' } + 1
            if (span <= LIMIT) return@mapNotNull null
            val key = "$path::${owner(code, match.start)}::${signature(code, match, close)}"
            val ratchet = ratchets[key]
            val line = code.take(match.start).count { it == '\n' } + 1
            when {
                ratchet == null -> "$path:$line: function ${match.name} spans $span lines, above $LIMIT"
                span > ratchet -> "$path:$line: legacy function ${match.name} grew to $span lines (ratchet $ratchet; split to <= $LIMIT)"
                else -> null
            }
        }
    }

    private fun kotlinMatches(code: String): List<FunctionMatch> =
        kotlinFunKeyword.findAll(code).mapNotNull { kw -> parseKotlinHeader(code, kw.range.first, kw.range.last + 1) }.toList()

    private fun parseKotlinHeader(code: String, funStart: Int, afterFun: Int): FunctionMatch? {
        var i = skipHorizontal(code, afterFun)
        if (i >= code.length || code.startsWith("interface", i) && code.getOrNull(i + 9)?.isWhitespace() == true) return null
        if (code[i] == '<') {
            i = skipBalancedAngles(code, i) ?: return null
            i = skipHorizontal(code, i)
        }
        var lastName: String? = null
        while (i < code.length) {
            val seg = readIdentOrBacktick(code, i) ?: return null
            lastName = seg.first
            i = seg.second
            if (code.getOrNull(i) == '<') i = skipBalancedAngles(code, i) ?: return null
            if (code.getOrNull(i) == '?') i++
            i = skipHorizontal(code, i)
            if (code.getOrNull(i) == '.') { i = skipHorizontal(code, i + 1); continue }
            if (code.getOrNull(i) == '(') {
                val name = lastName ?: return null
                return FunctionMatch(funStart, i, name, code.substring(afterFun, i))
            }
            return null
        }
        return null
    }

    private fun javaMatches(code: String): List<FunctionMatch> =
        javaMethod.findAll(code).mapNotNull { m ->
            if (javaTypeKeyword.containsMatchIn(m.value)) return@mapNotNull null
            val name = m.groupValues[1]
            FunctionMatch(m.range.first, m.range.last, name, name)
        }.toList()

    private fun skipBalancedAngles(code: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < code.length) {
            val ch = code[i]
            if (ch == '<') depth++
            else if (ch == '>' && (i == 0 || code[i - 1] != '-')) {
                if (--depth == 0) return i + 1
            } else if (ch == '{' || ch == ';') return null
            i++
        }
        return null
    }

    private fun readIdentOrBacktick(code: String, start: Int): Pair<String, Int>? {
        if (start >= code.length) return null
        if (code[start] == '`') {
            val close = code.indexOf('`', start + 1)
            if (close <= start + 1 || '\n' in code.substring(start, close)) return null
            return code.substring(start, close + 1) to (close + 1)
        }
        if (!code[start].isLetter() && code[start] != '_') return null
        var i = start + 1
        while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_')) i++
        return code.substring(start, i) to i
    }

    private fun skipHorizontal(code: String, start: Int): Int {
        var i = start
        while (i < code.length && (code[i] == ' ' || code[i] == '\t')) i++
        return i
    }

    private fun bodyStart(code: String, afterParams: Int, isKotlin: Boolean): Int? {
        var i = afterParams
        var last = afterParams - 1
        while (i < code.length) {
            when (code[i]) {
                '{', '=' -> return i
                ';', '}' -> return null
                '\n' -> {
                    val next = skipSpace(code, i + 1)
                    if (next == code.length) return null
                    val javaThrows = !isKotlin && (throwsStart.matchesAt(code, next) || endsWithWord(code, last, "throws"))
                    if (!javaThrows && code[next] !in "{=:" && !code.startsWith("where ", next) && code[last] !in ":,<") return null
                    i = next
                    continue
                }
            }
            if (!code[i].isWhitespace()) last = i
            i++
        }
        return null
    }

    private fun bodyEnd(code: String, start: Int): Int {
        val block = code[start] == '{'
        var depth = 0
        var i = start
        var last = start
        var conditionEnd = -1
        while (i < code.length) {
            val ch = code[i]
            when (ch) {
                '(', '[', '{' -> {
                    if (depth == 0 && ch == '(' && endsWithBranchKeyword(code, last)) {
                        conditionEnd = SourceSanitizer.closingParen(code, i) ?: -1
                    }
                    depth++
                }
                ')', ']', '}' -> {
                    if (depth == 0) return last + 1
                    if (--depth == 0 && block) return i + 1
                }
                ';' -> if (depth == 0) return last + 1
                '\n' -> if (depth == 0) {
                    val next = skipSpace(code, i + 1)
                    val trailingElvis = code[last] == ':' && last > 0 && code[last - 1] == '?'
                    val pending = last == conditionEnd || trailingElvis || code[last] in "=+-*/%.|&" || endsWithBranchKeyword(code, last)
                    if (!pending && !continuation.matchesAt(code, next)) return last + 1
                    i = next
                    continue
                }
            }
            if (!ch.isWhitespace()) last = i
            i++
        }
        return last + 1
    }

    private fun endsWithWord(code: String, last: Int, word: String): Boolean {
        var start = last
        while (start >= 0 && (code[start].isLetterOrDigit() || code[start] == '_')) start--
        return code.substring(start + 1, last + 1) == word
    }

    private fun endsWithBranchKeyword(code: String, last: Int): Boolean {
        var start = last
        while (start >= 0 && (code[start].isLetterOrDigit() || code[start] == '_')) start--
        return code.substring(start + 1, last + 1) in setOf("if", "when", "else", "try", "finally")
    }

    private fun skipSpace(code: String, start: Int): Int {
        var i = start
        while (i < code.length && code[i].isWhitespace()) i++
        return i
    }

    /** Only named enclosing types can own an exemption. Local and anonymous scopes stay distinct. */
    private fun owner(code: String, start: Int): String {
        val scopes = ArrayDeque<Int>()
        for (i in 0 until start) {
            if (code[i] == '{') scopes.addLast(i)
            if (code[i] == '}') scopes.removeLastOrNull()
        }
        if (scopes.isEmpty()) return "<top>"
        val names = typeDeclaration.findAll(code).takeWhile { it.range.first < start }.associate {
            SourceRulesTask.findTypeHeaderEnd(code, it.range.last + 1) to it.groupValues[1]
        }
        return scopes.joinToString(".") { names[it] ?: "<local>" }
    }

    private fun signature(code: String, match: FunctionMatch, close: Int): String {
        val name = match.headerText.replace(whitespace, "")
        val params = SourceRulesTask.splitTopLevelCommas(code.substring(match.openParen + 1, close))
        return params.filter { it.isNotBlank() }.joinToString(",", "$name(", ")") { param ->
            val type = param.substringAfter(':').substringBefore('=').replace(whitespace, "")
            if (varargModifier.containsMatchIn(param)) "vararg $type" else type
        }
    }
}
