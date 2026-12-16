/** Measure named functions from the declaration through the last line of the body on sanitized source. */
internal object FunctionLengthChecker {
    private val kotlinFunction = Regex(
        """\bfun\s+(?:<[^>{]+>\s*)?(?:[\w<>,?. \t]+\.)?(`[^`\n]+`|\w+)\s*\(""",
    )
    private val javaMethod = Regex(
        """(?m)^[ \t]*(?!(?:return|throw|else|new)\b)""" +
            """(?:(?:public|private|protected|static|final|abstract|synchronized|native)[ \t]+)*""" +
            """[\w<][\w.<>\[\], \t?]*[ \t]+(\w+)\s*\(""",
    )
    private val typeDeclaration = Regex("""(?<!:)\b(?:class|interface|object)\s+(`[^`\n]+`|\w+)""")
    private val continuation = Regex("""(?:\?\.|\.|\?:|&&|\|\||(?:else|catch|finally)\b)""")
    private val varargModifier = Regex("""^\s*vararg\s+""")
    private val whitespace = Regex("""\s+""")
    private const val LIMIT = SourceRulesTask.MAX_FUNCTION_LINES

    private val legacySpans = FunctionLengthChecker::class.java.getResourceAsStream("/legacy-long-functions.txt")!!
        .bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith('#') }.associate {
                it.substringAfter(' ') to it.substringBefore(' ').toInt()
            }
        }

    fun problems(path: String, code: String, isKotlin: Boolean): List<String> {
        val pattern = if (isKotlin) kotlinFunction else javaMethod
        return pattern.findAll(code).mapNotNull { match ->
            val start = match.range.first
            val close = SourceSanitizer.closingParen(code, match.range.last) ?: return@mapNotNull null
            val body = bodyStart(code, close + 1) ?: return@mapNotNull null
            val end = bodyEnd(code, body)
            val span = code.substring(start, end).count { it == '\n' } + 1
            if (span <= LIMIT) return@mapNotNull null
            val key = "$path::${owner(code, start)}::${signature(code, match, close)}"
            val ratchet = legacySpans[key]
            val line = code.take(start).count { it == '\n' } + 1
            val name = match.groupValues[1]
            when {
                ratchet == null -> "$path:$line: function $name spans $span lines, above $LIMIT"
                span > ratchet -> "$path:$line: legacy function $name grew to $span lines (ratchet $ratchet; split to <= $LIMIT)"
                else -> null
            }
        }.toList()
    }

    private fun bodyStart(code: String, afterParams: Int): Int? {
        var i = afterParams
        var last = afterParams - 1
        while (i < code.length) {
            when (code[i]) {
                '{', '=' -> return i
                ';', '}' -> return null
                '\n' -> {
                    val next = skipSpace(code, i + 1)
                    if (next == code.length) return null
                    if (code[next] !in "{=:" && !code.startsWith("where ", next) && code[last] !in ":,<") return null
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
                    val pending = last == conditionEnd || code[last] in "=+-*/%.|&" || endsWithBranchKeyword(code, last)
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

    private fun signature(code: String, match: MatchResult, close: Int): String {
        val name = match.value.removePrefix("fun").dropLast(1).replace(whitespace, "")
        val params = SourceRulesTask.splitTopLevelCommas(code.substring(match.range.last + 1, close))
        return params.filter { it.isNotBlank() }.joinToString(",", "$name(", ")") { param ->
            val type = param.substringAfter(':').substringBefore('=').replace(whitespace, "")
            if (varargModifier.containsMatchIn(param)) "vararg $type" else type
        }
    }
}
