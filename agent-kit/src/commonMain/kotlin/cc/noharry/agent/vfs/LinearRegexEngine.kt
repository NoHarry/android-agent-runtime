package cc.noharry.agent.vfs

/**
 * Pure-Kotlin Thompson NFA linear-time regex engine (`O(states * input.length)`).
 *
 * Guarantees immunity to catastrophic backtracking across JVM, Android, and iOS without
 * external regex library dependencies. Supports literals, `.`, character classes (`[a-z0-9_]`,
 * negated `[^...]`), shorthand classes (`\d`, `\D`, `\w`, `\W`, `\s`, `\S`), anchors (`^`, `$`,
 * `\b`, `\B`), grouping (`(...)`, `(?:...)`), alternation (`|`), and quantifiers (`?`, `*`, `+`,
 * `{m}`, `{m,}`, `{m,n}` — greedy or non-greedy suffix `?`). Rejects backreferences and lookarounds.
 */
internal class LinearRegex private constructor(
    private val states: Array<NfaState>,
    private val startState: Int,
    private val acceptState: Int,
    private val ignoreCase: Boolean,
) {
    fun containsMatchIn(input: CharSequence): Boolean {
        val n = input.length
        val numStates = states.size
        val current = IntArray(numStates)
        val next = IntArray(numStates)
        val visitedGen = IntArray(numStates)
        val workStack = IntArray(numStates)
        var gen = 0
        var curCount = 0
        for (pos in 0..n) {
            gen++
            val prevCount = curCount
            curCount = 0
            for (i in 0 until prevCount) {
                curCount = addEpsilonClosure(current[i], input, pos, gen, visitedGen, workStack, next, curCount)
            }
            curCount = addEpsilonClosure(startState, input, pos, gen, visitedGen, workStack, next, curCount)
            for (i in 0 until curCount) if (next[i] == acceptState) return true
            if (pos == n) break
            val ch = input[pos]
            var nextCount = 0
            for (i in 0 until curCount) {
                val st = states[next[i]]
                if (st is NfaState.Consume && st.matches(ch, ignoreCase)) current[nextCount++] = st.out
            }
            curCount = nextCount
        }
        return false
    }

    private fun addEpsilonClosure(
        initialId: Int, input: CharSequence, pos: Int, gen: Int,
        visitedGen: IntArray, workStack: IntArray, target: IntArray, initialCount: Int,
    ): Int {
        var count = initialCount
        var sp = 0
        workStack[sp++] = initialId
        while (sp > 0) {
            val stateId = workStack[--sp]
            if (stateId < 0 || visitedGen[stateId] == gen) continue
            visitedGen[stateId] = gen
            when (val st = states[stateId]) {
                is NfaState.Split -> {
                    if (st.out2 >= 0) workStack[sp++] = st.out2
                    if (st.out1 >= 0) workStack[sp++] = st.out1
                }
                is NfaState.Anchor -> if (st.matches(input, pos) && st.out >= 0) workStack[sp++] = st.out
                else -> target[count++] = stateId
            }
        }
        return count
    }

    companion object {
        private const val MAX_PATTERN_CHARS = 512
        internal const val MAX_STATES = 2048
        internal const val MAX_QUANTIFIER_BOUND = 64

        fun compile(pattern: String, ignoreCase: Boolean = false): LinearRegex? {
            if (pattern.length > MAX_PATTERN_CHARS) return null
            val parser = RegexParser(pattern)
            val ast = parser.parse() ?: return null
            val builder = NfaBuilder(MAX_STATES)
            val frag = builder.emit(ast) ?: return null
            val accept = builder.addState(NfaState.Accept) ?: return null
            builder.patch(frag.outs, accept)
            return LinearRegex(builder.build(), frag.start, accept, ignoreCase)
        }
    }
}

private sealed interface NfaState {
    data object Accept : NfaState
    class Split(var out1: Int, var out2: Int) : NfaState
    class Anchor(val kind: AnchorKind, var out: Int = -1) : NfaState {
        fun matches(input: CharSequence, pos: Int): Boolean = when (kind) {
            AnchorKind.START -> pos == 0
            AnchorKind.END -> pos == input.length
            AnchorKind.WORD_BOUNDARY -> isWordAt(input, pos - 1) != isWordAt(input, pos)
            AnchorKind.NON_WORD_BOUNDARY -> isWordAt(input, pos - 1) == isWordAt(input, pos)
        }
    }
    class Consume(val matcher: CharPredicate, var out: Int = -1) : NfaState {
        fun matches(ch: Char, ignoreCase: Boolean): Boolean = matcher.matches(ch, ignoreCase)
    }
}

private enum class AnchorKind { START, END, WORD_BOUNDARY, NON_WORD_BOUNDARY }

private fun interface CharPredicate {
    fun matches(ch: Char, ignoreCase: Boolean): Boolean
}

private sealed interface RegexAst {
    data object Empty : RegexAst
    data class Literal(val ch: Char) : RegexAst
    data object AnyChar : RegexAst
    data class Shorthand(val code: Char) : RegexAst
    data class CharClass(val negated: Boolean, val items: List<ClassItem>) : RegexAst
    data class Anchor(val kind: AnchorKind) : RegexAst
    data class Concat(val parts: List<RegexAst>) : RegexAst
    data class Alt(val branches: List<RegexAst>) : RegexAst
    data class Repeat(val body: RegexAst, val min: Int, val max: Int?) : RegexAst
}

private sealed interface ClassItem {
    data class Single(val ch: Char) : ClassItem
    data class Range(val start: Char, val end: Char) : ClassItem
    data class Shorthand(val code: Char) : ClassItem
}

private class RegexParser(private val src: String) {
    private var pos = 0

    fun parse(): RegexAst? {
        val node = parseAlt() ?: return null
        return if (pos == src.length) node else null
    }

    private fun parseAlt(): RegexAst? {
        val branches = mutableListOf(parseConcat() ?: return null)
        while (pos < src.length && src[pos] == '|') {
            pos++
            branches += parseConcat() ?: return null
        }
        return if (branches.size == 1) branches[0] else RegexAst.Alt(branches)
    }

    private fun parseConcat(): RegexAst? {
        val parts = mutableListOf<RegexAst>()
        while (pos < src.length && src[pos] != ')' && src[pos] != '|') {
            parts += parseQuantified() ?: return null
        }
        return when (parts.size) {
            0 -> RegexAst.Empty
            1 -> parts[0]
            else -> RegexAst.Concat(parts)
        }
    }

    private fun parseQuantified(): RegexAst? {
        var atom = parseAtom() ?: return null
        while (pos < src.length) {
            val quant = when (src[pos]) {
                '*' -> { pos++; 0 to null }
                '+' -> { pos++; 1 to null }
                '?' -> { pos++; 0 to 1 }
                '{' -> when (val b = parseBraceQuantifier()) {
                    BraceQuant.NotQuantifier -> break
                    BraceQuant.Invalid -> return null
                    is BraceQuant.Range -> b.min to b.max
                }
                else -> break
            }
            if (pos < src.length && src[pos] == '+') return null // Reject possessive quantifiers cleanly
            if (pos < src.length && src[pos] == '?') pos++
            atom = RegexAst.Repeat(atom, quant.first, quant.second)
        }
        return atom
    }

    private sealed interface BraceQuant {
        data object NotQuantifier : BraceQuant
        data object Invalid : BraceQuant
        data class Range(val min: Int, val max: Int?) : BraceQuant
    }

    private fun parseBraceQuantifier(): BraceQuant {
        val save = pos
        pos++ // consume '{'
        val min = readNumber() ?: run { pos = save; return BraceQuant.NotQuantifier }
        if (pos < src.length && src[pos] == '}') {
            pos++
            return if (min > LinearRegex.MAX_QUANTIFIER_BOUND) BraceQuant.Invalid else BraceQuant.Range(min, min)
        }
        if (pos >= src.length || src[pos] != ',') { pos = save; return BraceQuant.NotQuantifier }
        pos++ // consume ','
        if (pos < src.length && src[pos] == '}') {
            pos++
            return if (min > LinearRegex.MAX_QUANTIFIER_BOUND) BraceQuant.Invalid else BraceQuant.Range(min, null)
        }
        val max = readNumber() ?: run { pos = save; return BraceQuant.NotQuantifier }
        if (pos >= src.length || src[pos] != '}') { pos = save; return BraceQuant.NotQuantifier }
        pos++
        return if (max < min || max > LinearRegex.MAX_QUANTIFIER_BOUND) BraceQuant.Invalid else BraceQuant.Range(min, max)
    }

    private fun parseAtom(): RegexAst? {
        if (pos >= src.length) return null
        return when (val ch = src[pos]) {
            '^' -> { pos++; RegexAst.Anchor(AnchorKind.START) }
            '$' -> { pos++; RegexAst.Anchor(AnchorKind.END) }
            '.' -> { pos++; RegexAst.AnyChar }
            '(' -> parseGroup()
            '[' -> parseCharClass()
            '\\' -> parseEscapeAtom()
            '*', '+', '?', ')' -> null
            else -> { pos++; RegexAst.Literal(ch) }
        }
    }

    private fun parseGroup(): RegexAst? {
        pos++ // '('
        if (pos < src.length && src[pos] == '?') {
            if (pos + 1 < src.length && src[pos + 1] == ':') pos += 2
            else return null // Reject lookarounds / unsupported group flags cleanly
        }
        val inner = parseAlt() ?: return null
        if (pos >= src.length || src[pos] != ')') return null
        pos++
        return inner
    }

    private fun parseEscapeAtom(): RegexAst? {
        pos++ // '\'
        if (pos >= src.length) return null
        val ch = src[pos++]
        return when (ch) {
            in '1'..'9' -> null // Reject backreferences
            'b' -> RegexAst.Anchor(AnchorKind.WORD_BOUNDARY)
            'B' -> RegexAst.Anchor(AnchorKind.NON_WORD_BOUNDARY)
            'd', 'D', 'w', 'W', 's', 'S' -> RegexAst.Shorthand(ch)
            'n' -> RegexAst.Literal('\n')
            'r' -> RegexAst.Literal('\r')
            't' -> RegexAst.Literal('\t')
            else -> RegexAst.Literal(ch)
        }
    }

    private fun parseCharClass(): RegexAst? {
        pos++ // '['
        val negated = pos < src.length && src[pos] == '^'
        if (negated) pos++
        val items = mutableListOf<ClassItem>()
        while (pos < src.length && (src[pos] != ']' || items.isEmpty())) {
            val first = parseClassItem() ?: return null
            if (first is ClassItem.Single && pos + 1 < src.length && src[pos] == '-' && src[pos + 1] != ']') {
                pos++ // '-'
                val end = parseClassItem() as? ClassItem.Single ?: return null
                if (end.ch < first.ch) return null
                items += ClassItem.Range(first.ch, end.ch)
            } else {
                items += first
            }
        }
        if (pos >= src.length || src[pos] != ']') return null
        pos++
        return RegexAst.CharClass(negated, items)
    }

    private fun parseClassItem(): ClassItem? {
        if (pos >= src.length) return null
        val ch = src[pos++]
        if (ch != '\\') return ClassItem.Single(ch)
        if (pos >= src.length) return null
        return when (val esc = src[pos++]) {
            'd', 'D', 'w', 'W', 's', 'S' -> ClassItem.Shorthand(esc)
            'n' -> ClassItem.Single('\n')
            'r' -> ClassItem.Single('\r')
            't' -> ClassItem.Single('\t')
            else -> ClassItem.Single(esc)
        }
    }

    private fun readNumber(): Int? {
        val start = pos
        while (pos < src.length && src[pos] in '0'..'9') pos++
        if (pos == start) return null
        return src.substring(start, pos).toIntOrNull()
    }
}

private class NfaFrag(val start: Int, val outs: MutableList<(Int) -> Unit>)

private class NfaBuilder(private val maxStates: Int) {
    private val list = mutableListOf<NfaState>()

    fun addState(state: NfaState): Int? {
        if (list.size >= maxStates) return null
        list += state
        return list.lastIndex
    }

    fun patch(outs: List<(Int) -> Unit>, target: Int) = outs.forEach { it(target) }

    fun build(): Array<NfaState> = list.toTypedArray()

    fun emit(ast: RegexAst): NfaFrag? = when (ast) {
        RegexAst.Empty -> emitEmpty()
        is RegexAst.Literal -> emitConsume { c, ic -> charsEqual(c, ast.ch, ic) }
        RegexAst.AnyChar -> emitConsume { c, _ -> c != '\n' && c != '\r' }
        is RegexAst.Shorthand -> emitConsume { c, _ -> matchShorthand(ast.code, c) }
        is RegexAst.CharClass -> emitConsume { c, ic -> matchCharClass(ast, c, ic) }
        is RegexAst.Anchor -> emitAnchor(ast.kind)
        is RegexAst.Concat -> emitConcat(ast.parts)
        is RegexAst.Alt -> emitAlt(ast.branches)
        is RegexAst.Repeat -> emitRepeat(ast.body, ast.min, ast.max)
    }

    private fun emitEmpty(): NfaFrag? {
        val st = NfaState.Split(-1, -1)
        val id = addState(st) ?: return null
        return NfaFrag(id, mutableListOf({ t -> st.out1 = t; st.out2 = t }))
    }

    private fun emitConsume(pred: CharPredicate): NfaFrag? {
        val st = NfaState.Consume(pred)
        val id = addState(st) ?: return null
        return NfaFrag(id, mutableListOf({ t -> st.out = t }))
    }

    private fun emitAnchor(kind: AnchorKind): NfaFrag? {
        val st = NfaState.Anchor(kind)
        val id = addState(st) ?: return null
        return NfaFrag(id, mutableListOf({ t -> st.out = t }))
    }

    private fun emitConcat(parts: List<RegexAst>): NfaFrag? {
        if (parts.isEmpty()) return emitEmpty()
        var acc = emit(parts[0]) ?: return null
        for (i in 1 until parts.size) {
            val next = emit(parts[i]) ?: return null
            patch(acc.outs, next.start)
            acc = NfaFrag(acc.start, next.outs)
        }
        return acc
    }

    private fun emitAlt(branches: List<RegexAst>): NfaFrag? {
        var acc = emit(branches[0]) ?: return null
        for (i in 1 until branches.size) {
            val right = emit(branches[i]) ?: return null
            val split = NfaState.Split(acc.start, right.start)
            val id = addState(split) ?: return null
            val merged = mutableListOf<(Int) -> Unit>()
            merged += acc.outs
            merged += right.outs
            acc = NfaFrag(id, merged)
        }
        return acc
    }

    private fun emitRepeat(body: RegexAst, min: Int, max: Int?): NfaFrag? {
        val seq = mutableListOf<NfaFrag>()
        repeat(min) { seq += emit(body) ?: return null }
        if (max == null) {
            val sub = emit(body) ?: return null
            val split = NfaState.Split(sub.start, -1)
            val sid = addState(split) ?: return null
            patch(sub.outs, sid)
            seq += NfaFrag(sid, mutableListOf({ t -> split.out2 = t }))
        } else {
            repeat(max - min) {
                val sub = emit(body) ?: return null
                val split = NfaState.Split(sub.start, -1)
                val sid = addState(split) ?: return null
                val outs = mutableListOf<(Int) -> Unit>()
                outs += sub.outs
                outs += { t -> split.out2 = t }
                seq += NfaFrag(sid, outs)
            }
        }
        if (seq.isEmpty()) return emitEmpty()
        var acc = seq[0]
        for (i in 1 until seq.size) {
            patch(acc.outs, seq[i].start)
            acc = NfaFrag(acc.start, seq[i].outs)
        }
        return acc
    }
}

private fun charsEqual(a: Char, b: Char, ignoreCase: Boolean): Boolean =
    if (ignoreCase) a.lowercaseChar() == b.lowercaseChar() else a == b

private fun isWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'

private fun isWordAt(input: CharSequence, index: Int): Boolean =
    index in 0 until input.length && isWordChar(input[index])

private fun matchShorthand(code: Char, ch: Char): Boolean = when (code) {
    'd' -> ch in '0'..'9'
    'D' -> ch !in '0'..'9'
    'w' -> isWordChar(ch)
    'W' -> !isWordChar(ch)
    's' -> ch.isWhitespace()
    'S' -> !ch.isWhitespace()
    else -> false
}

private fun matchCharClass(cls: RegexAst.CharClass, ch: Char, ignoreCase: Boolean): Boolean {
    val hit = cls.items.any { item ->
        when (item) {
            is ClassItem.Single -> charsEqual(ch, item.ch, ignoreCase)
            is ClassItem.Range -> ch in item.start..item.end || (
                ignoreCase && (ch.lowercaseChar() in item.start..item.end || ch.uppercaseChar() in item.start..item.end)
                )
            is ClassItem.Shorthand -> matchShorthand(item.code, ch)
        }
    }
    return if (cls.negated) !hit else hit
}
