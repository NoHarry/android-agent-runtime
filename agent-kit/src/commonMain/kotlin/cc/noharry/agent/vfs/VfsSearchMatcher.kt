package cc.noharry.agent.vfs

/** Linear-time Thompson NFA / literal line matcher immune to catastrophic backtracking on all line lengths. */
class VfsSearchMatcher(
    pattern: String,
    private val ignoreCase: Boolean = true,
    literalOnly: Boolean = false,
) {
    private val literal = pattern
    private val nfa: LinearRegex? = if (literalOnly) null else LinearRegex.compile(pattern, ignoreCase)

    fun matches(line: String): Boolean =
        nfa?.containsMatchIn(line) ?: (line.indexOf(literal, ignoreCase = ignoreCase) >= 0)

    companion object {
        /** Returns true iff [pattern] compiles to a bounded linear-time Thompson NFA (no backreferences/lookarounds/state blowup). */
        fun isSafeRegexPattern(pattern: String): Boolean =
            pattern.isNotEmpty() && LinearRegex.compile(pattern, ignoreCase = false) != null
    }
}

/** Precompiled, linear/DP glob matcher supporting `*`, `**`, `?`, and bounded `{a,b}` expansion (zero exponential blowup). */
class CompiledVfsGlob internal constructor(
    private val variants: List<List<String>>,
    private val matchBasenameOnly: Boolean,
) {
    fun matches(path: String): Boolean {
        val normPath = path.replace('\\', '/').trimStart('/')
        if (variants.isEmpty()) return true
        val target = if (matchBasenameOnly) normPath.substringAfterLast('/') else normPath
        val pathSegs = target.split('/')
        return variants.any { patSegs -> matchSegmentsDp(pathSegs, patSegs) }
    }

    private fun matchSegmentsDp(path: List<String>, pat: List<String>): Boolean {
        val m = path.size
        val n = pat.size
        var prev = BooleanArray(n + 1)
        prev[0] = true
        for (j in 1..n) {
            if (pat[j - 1] == "**") prev[j] = prev[j - 1]
        }
        for (i in 1..m) {
            val cur = BooleanArray(n + 1)
            for (j in 1..n) {
                cur[j] = if (pat[j - 1] == "**") {
                    cur[j - 1] || prev[j]
                } else {
                    prev[j - 1] && matchSegment(path[i - 1], pat[j - 1])
                }
            }
            prev = cur
        }
        return prev[n]
    }

    private fun matchSegment(text: String, glob: String): Boolean {
        var ti = 0
        var gi = 0
        var star = -1
        var match = 0
        while (ti < text.length) {
            when {
                gi < glob.length && (glob[gi] == '?' || glob[gi] == text[ti]) -> { ti++; gi++ }
                gi < glob.length && glob[gi] == '*' -> { star = gi++; match = ti }
                star >= 0 -> { gi = star + 1; ti = ++match }
                else -> return false
            }
        }
        while (gi < glob.length && glob[gi] == '*') gi++
        return gi == glob.length
    }
}

/** Deterministic, regex-free path glob matcher with strict complexity bounds. */
object VfsGlobMatcher {
    private const val MAX_PATTERN_CHARS = 256
    private const val MAX_EXPANDED_VARIANTS = 32

    fun compile(pattern: String): CompiledVfsGlob? {
        if (pattern.length > MAX_PATTERN_CHARS) return null
        val normPat = pattern.replace('\\', '/').trimStart('/')
        if (normPat.isEmpty()) return CompiledVfsGlob(emptyList(), matchBasenameOnly = false)
        val expanded = expandBracesBounded(normPat) ?: return null
        val matchBasenameOnly = '/' !in normPat
        val normalized = expanded.map { pat -> collapseGlobstars(pat.split('/')) }
        return CompiledVfsGlob(normalized, matchBasenameOnly)
    }

    fun matches(path: String, pattern: String): Boolean =
        compile(pattern)?.matches(path) ?: false

    private fun collapseGlobstars(segments: List<String>): List<String> = buildList(segments.size) {
        for (seg in segments) {
            if (seg == "**" && lastOrNull() == "**") continue
            add(seg)
        }
    }

    private fun expandBracesBounded(pattern: String): List<String>? {
        var current = listOf(pattern)
        while (true) {
            val next = mutableListOf<String>()
            var expandedAny = false
            for (item in current) {
                val open = item.indexOf('{')
                val close = if (open >= 0) item.indexOf('}', open + 1) else -1
                if (open < 0 || close < 0) {
                    next += item
                    continue
                }
                expandedAny = true
                val prefix = item.substring(0, open)
                val suffix = item.substring(close + 1)
                val alts = item.substring(open + 1, close).split(',')
                if (next.size + alts.size > MAX_EXPANDED_VARIANTS) return null
                for (alt in alts) next += "$prefix$alt$suffix"
            }
            if (!expandedAny) return current
            if (next.size > MAX_EXPANDED_VARIANTS) return null
            current = next
        }
    }
}

internal class VfsTextByteCache(
    private val encodeCounter: String,
) {
    private val entries = linkedMapOf<String, Entry>()

    fun bytes(path: String, version: Long, text: String): ByteArray {
        val cached = entries[path]
        if (cached != null && cached.version == version) return cached.bytes
        return encode(path = path, version = version, text = text, keepText = false)
    }

    fun bytes(path: String, text: String): ByteArray {
        val cached = entries[path]
        if (cached != null && cached.text == text) return cached.bytes
        return encode(path = path, version = null, text = text, keepText = true)
    }

    fun invalidate(path: String) {
        entries.remove(path)
    }

    fun clear() {
        entries.clear()
    }

    private fun encode(path: String, version: Long?, text: String, keepText: Boolean): ByteArray {
        VfsPerformanceCounters.increment(encodeCounter)
        val bytes = text.encodeToByteArray()
        entries[path] = Entry(version = version, text = if (keepText) text else null, bytes = bytes)
        return bytes
    }

    private data class Entry(
        val version: Long?,
        val text: String?,
        val bytes: ByteArray,
    )
}

internal fun String.utf8EncodedSize(): Long {
    var size = 0L
    var index = 0
    while (index < length) {
        val ch = this[index]
        val code = ch.code
        when {
            code <= ONE_BYTE_UTF8_MAX -> size += 1
            code <= TWO_BYTE_UTF8_MAX -> size += 2
            ch.isHighSurrogate() &&
                index + 1 < length &&
                this[index + 1].isLowSurrogate() -> {
                size += 4
                index += 1
            }
            ch.isSurrogate() -> size += 1
            else -> size += 3
        }
        index += 1
    }
    return size
}

private const val ONE_BYTE_UTF8_MAX = 0x7F
private const val TWO_BYTE_UTF8_MAX = 0x7FF
