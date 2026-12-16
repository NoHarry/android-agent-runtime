/**
 * Kotlin/Java-aware source sanitizer that blanks comments (including nested Kotlin block comments) and string/char
 * literal text while preserving offsets, line counts and executable `${...}` interpolation code in Kotlin strings.
 */
internal object SourceSanitizer {
    private const val MODE_NORMAL_STR = -1
    private const val MODE_RAW_STR = -2

    fun sanitizeLines(text: String, isKotlin: Boolean): List<String> =
        sanitize(text, isKotlin).reader().readLines()

    fun sanitize(text: String, isKotlin: Boolean): String {
        val state = SanitizerState(text, isKotlin)
        state.run()
        return state.out.toString()
    }

    private val ANNOTATION = Regex("""(?<![\w`])@[A-Za-z_][\w.:]*(?:[ \t]*\()?""")

    /** Blank annotations on sanitized input so nested arguments cannot obscure the declaration that follows. */
    fun withoutAnnotations(code: String): String {
        if ('@' !in code) return code
        val out = StringBuilder(code)
        var i = 0
        while (i < code.length) {
            val match = ANNOTATION.find(code, i) ?: break
            i = match.range.last + 1
            if (code[i - 1] == '(') i = (closingParen(code, i - 1) ?: (i - 1)) + 1
            for (index in match.range.first until i) {
                if (code[index] != '\n') out[index] = ' '
            }
        }
        return out.toString()
    }

    fun closingParen(code: String, open: Int): Int? {
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '(') depth++
            if (code[i] == ')' && --depth == 0) return i
        }
        return null
    }

    private class SanitizerState(private val text: String, private val isKotlin: Boolean) {
        val out = StringBuilder(text.length)
        private val stack = ArrayDeque<Int>()
        private var blockDepth = 0
        private var i = 0

        fun run() {
            while (i < text.length) {
                when {
                    blockDepth > 0 -> stepBlockComment()
                    stack.lastOrNull() == MODE_RAW_STR -> stepRawString()
                    stack.lastOrNull() == MODE_NORMAL_STR -> stepNormalString()
                    else -> stepCode()
                }
            }
        }

        private fun stepBlockComment() {
            when {
                text[i] == '\n' -> { out.append('\n'); i++ }
                isKotlin && text.startsWith("/*", i) -> { blockDepth++; out.append("  "); i += 2 }
                text.startsWith("*/", i) -> { blockDepth--; out.append("  "); i += 2 }
                else -> { out.append(' '); i++ }
            }
        }

        private fun stepRawString() {
            when {
                text[i] == '\n' -> { out.append('\n'); i++ }
                !isKotlin && text[i] == '\\' && i + 1 < text.length -> {
                    out.append(' ')
                    out.append(if (text[i + 1] == '\n') '\n' else ' ')
                    i += 2
                }
                text.startsWith("\"\"\"", i) -> {
                    var quotes = 3
                    if (isKotlin) {
                        while (i + quotes < text.length && text[i + quotes] == '"') quotes++
                    }
                    repeat(quotes - 1) { out.append(' ') }
                    out.append(']')
                    stack.removeLast()
                    i += quotes
                }
                isKotlin && text.startsWith("\${", i) -> {
                    stack.addLast(0)
                    out.append("  ")
                    i += 2
                }
                else -> { out.append(' '); i++ }
            }
        }

        private fun stepNormalString() {
            when {
                text[i] == '\n' -> { out.append('\n'); i++ }
                text[i] == '\\' && i + 1 < text.length -> {
                    out.append(' ')
                    out.append(if (text[i + 1] == '\n') '\n' else ' ')
                    i += 2
                }
                text[i] == '"' -> { stack.removeLast(); out.append(']'); i++ }
                isKotlin && text.startsWith("\${", i) -> {
                    stack.addLast(0)
                    out.append("  ")
                    i += 2
                }
                else -> { out.append(' '); i++ }
            }
        }

        private fun stepCode() {
            when {
                text.startsWith("//", i) -> {
                    while (i < text.length && text[i] != '\n') { out.append(' '); i++ }
                }
                text.startsWith("/*", i) -> { blockDepth = 1; out.append("  "); i += 2 }
                text.startsWith("\"\"\"", i) -> {
                    // Keep each literal as a balanced group, even across lines or around interpolations.
                    stack.addLast(MODE_RAW_STR); out.append("[  "); i += 3
                }
                text[i] == '"' -> { stack.addLast(MODE_NORMAL_STR); out.append('['); i++ }
                text[i] == '\'' -> skipCharLiteral()
                else -> emitCodeChar()
            }
        }

        private fun emitCodeChar() {
            val ch = text[i++]
            val top = stack.lastOrNull()
            if (top != null && top >= 0) {
                if (ch == '}' && top == 0) {
                    stack.removeLast()
                    out.append(' ')
                    return
                }
                if (ch == '{') stack[stack.lastIndex] = top + 1
                else if (ch == '}') stack[stack.lastIndex] = top - 1
            }
            out.append(ch)
        }

        private fun skipCharLiteral() {
            out.append('0')
            i++
            while (i < text.length) {
                val ch = text[i]
                if (ch == '\n') return
                if (ch == '\\' && i + 1 < text.length) {
                    out.append("  ")
                    i += 2
                } else if (ch == '\'') {
                    out.append(' ')
                    i++
                    return
                } else {
                    out.append(' ')
                    i++
                }
            }
        }
    }
}
