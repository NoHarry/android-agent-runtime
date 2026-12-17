@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Memory-bounded unified diff preview accumulator enforcing [maxChars] before allocation growth. */
@ExperimentalAgentRuntimeApi
class BoundedDiffBuilder(private val maxChars: Int = PatchLimits().maxDiffPreviewChars) {
    private val sb = StringBuilder(minOf(maxChars, 1_024))
    var truncated: Boolean = false
        private set

    val isFull: Boolean get() = truncated

    fun append(text: CharSequence): BoundedDiffBuilder {
        if (truncated) return this
        val remaining = maxChars - sb.length
        if (remaining <= 0) { truncated = true; return this }
        if (text.length <= remaining) sb.append(text)
        else { sb.append(text, 0, remaining); truncated = true }
        return this
    }

    fun append(c: Char): BoundedDiffBuilder {
        if (truncated) return this
        if (sb.length < maxChars) sb.append(c) else truncated = true
        return this
    }

    fun build(): String =
        if (truncated) sb.toString().trimEnd('\n') + "\n... [diff truncated]"
        else sb.toString().trimEnd('\n')

    fun appendAddDiff(path: String, lines: List<String>) {
        if (isFull) return
        append("--- /dev/null\n+++ b/").append(path).append('\n')
        for (line in lines) {
            if (isFull) break
            append('+').append(line).append('\n')
        }
    }

    fun countLinesAndAppendDeleteDiff(path: String, raw: String): Int {
        if (!isFull) append("--- a/").append(path).append("\n+++ /dev/null\n")
        if (raw.isEmpty()) return 0
        var count = 0
        var i = 0
        while (i < raw.length) {
            val start = i
            while (i < raw.length && raw[i] != '\n' && raw[i] != '\r') i++
            if (!isFull) append('-').append(raw.subSequence(start, i)).append('\n')
            if (i < raw.length) i += if (raw[i] == '\r' && i + 1 < raw.length && raw[i + 1] == '\n') 2 else 1
            count++
        }
        return count
    }

    fun appendUpdateDiff(src: String, dst: String, hunks: List<PatchHunk>) {
        if (isFull) return
        append("--- a/").append(src).append("\n+++ b/").append(dst).append('\n')
        for (hunk in hunks) {
            if (isFull) break
            val label = hunk.header.display()
            append("@@ ")
            if (label.isNotEmpty()) append(label).append(' ')
            append("@@\n")
            for (line in hunk.lines) {
                if (isFull) break
                val prefix = when (line.kind) {
                    HunkLineKind.CONTEXT -> ' '
                    HunkLineKind.REMOVE -> '-'
                    HunkLineKind.ADD -> '+'
                }
                append(prefix).append(line.text).append('\n')
            }
        }
    }
}
