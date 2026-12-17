@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/**
 * Pure multiplatform bounded text-edit planner for `edit_file`:
 * - Single-pass bounded ambiguity detection (never allocates O(fileSize) spans)
 * - CRLF-tolerant offset mapping back to exact original file indices
 * - Streaming bounded `replace_all` enforcing [maxFileBytes] incrementally before expansion
 * - Actionable not-found line hints and bounded unified diff previews
 */
@ExperimentalAgentRuntimeApi
object TextEditPlanner {
    private data class MatchSpan(val start: Int, val endExclusive: Int, val usesCrlf: Boolean)

    private data class MatchPlan(val spans: List<MatchSpan>, val firstMatchLines: List<Int>, val hasMore: Boolean = false) {
        val count: Int get() = spans.size
    }

    fun validateInputs(oldString: String, newString: String, path: String, maxFileBytes: Long = PatchLimits().maxFileBytes) {
        if (oldString.isEmpty()) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Parameter 'old_string' must not be empty.",
                path = path,
                hint = "Use write_file to create or completely overwrite a file.",
            )
        }
        if (oldString == newString) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Parameters 'old_string' and 'new_string' are identical (no-op edit).",
                path = path,
            )
        }
        if (utf8ByteLength(newString) > maxFileBytes) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Replacement 'new_string' exceeds maximum editable file size ($maxFileBytes bytes).",
                path = path,
            )
        }
    }

    fun planEdit(
        originalText: String,
        oldString: String,
        newString: String,
        path: String,
        replaceAll: Boolean = false,
        maxFileBytes: Long = PatchLimits().maxFileBytes,
        maxDiffPreviewChars: Int = 6_144,
    ): PlannedTextEdit {
        validateInputs(oldString, newString, path, maxFileBytes)
        val (updatedText, count) = if (replaceAll) {
            planReplaceAll(originalText, oldString, newString, path, maxFileBytes)
        } else {
            planSingleReplace(originalText, oldString, newString, path, maxFileBytes)
        }
        val updatedBytes = updatedText.encodeToByteArray()
        if (updatedBytes.size.toLong() > maxFileBytes) throw tooLargeEditError(path, maxFileBytes)
        val diff = runCatching { buildSimpleDiff(path, originalText, updatedText, maxDiffPreviewChars) }.getOrDefault("")
        return PlannedTextEdit(
            updatedText = updatedText,
            updatedBytes = updatedBytes,
            replacements = count,
            addedLines = countLines(newString) * count,
            removedLines = countLines(oldString) * count,
            totalLines = countLines(updatedText),
            diffPreview = diff,
        )
    }

    fun utf8ByteLength(s: CharSequence, start: Int = 0, end: Int = s.length): Long {
        var total = 0L
        var i = start
        while (i < end) {
            val c = s[i]
            when {
                c.code <= 0x7F -> total += 1
                c.code <= 0x7FF -> total += 2
                c.isHighSurrogate() && i + 1 < end && s[i + 1].isLowSurrogate() -> { total += 4; i++ }
                else -> total += 3
            }
            i++
        }
        return total
    }

    fun countLines(text: String): Int =
        if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1

    fun buildSimpleDiff(path: String, oldText: String?, newText: String, maxDiffPreviewChars: Int = 6_144): String {
        val oldLines = oldText?.lines().orEmpty()
        val newLines = newText.lines()
        var prefix = 0
        while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) prefix++
        var oldEnd = oldLines.size
        var newEnd = newLines.size
        while (oldEnd > prefix && newEnd > prefix && oldLines[oldEnd - 1] == newLines[newEnd - 1]) { oldEnd--; newEnd-- }
        val sb = StringBuilder()
        sb.append("--- ").append(if (oldText == null) "/dev/null" else "a/$path").append('\n')
        sb.append("+++ b/").append(path).append('\n')
        val ctxStart = maxOf(0, prefix - 2)
        val ctxOldEnd = minOf(oldLines.size, oldEnd + 2)
        val ctxNewEnd = minOf(newLines.size, newEnd + 2)
        sb.append("@@ -").append(ctxStart + 1).append(',').append(ctxOldEnd - ctxStart)
            .append(" +").append(ctxStart + 1).append(',').append(ctxNewEnd - ctxStart).append(" @@\n")
        for (i in ctxStart until prefix) sb.append(' ').append(oldLines[i]).append('\n')
        for (i in prefix until oldEnd) sb.append('-').append(oldLines[i]).append('\n')
        for (i in prefix until newEnd) sb.append('+').append(newLines[i]).append('\n')
        for (i in oldEnd until ctxOldEnd) sb.append(' ').append(oldLines[i]).append('\n')
        return if (sb.length > maxDiffPreviewChars) {
            sb.substring(0, maxDiffPreviewChars) + "\n... [diff truncated]"
        } else {
            sb.toString().trimEnd('\n')
        }
    }

    private fun planReplaceAll(original: String, oldStr: String, newStr: String, path: String, maxBytes: Long): Pair<String, Int> =
        replaceAllBounded(original, oldStr, newStr, path, maxBytes)
            ?: replaceAllCrlfBounded(original, oldStr, newStr, path, maxBytes)
            ?: throw notFoundError(original, oldStr, path)

    private fun planSingleReplace(original: String, oldStr: String, newStr: String, path: String, maxBytes: Long): Pair<String, Int> {
        val match = findMatchesBounded(original, oldStr, maxMatches = 8)
            ?: findCrlfSpanMatchesBounded(original, oldStr, maxMatches = 8)
            ?: throw notFoundError(original, oldStr, path)
        if (match.count > 1) {
            val lines = match.firstMatchLines.joinToString(", ")
            val suffix = if (match.hasMore) "+" else ""
            throw PatchException(
                code = PatchErrorCodes.EDIT_AMBIGUOUS_MATCH,
                message = "Found ${match.count}$suffix occurrences of 'old_string' in '$path' (lines $lines).",
                path = path,
                hint = "Include more surrounding lines in 'old_string' to uniquely identify the target, or pass replace_all=true.",
            )
        }
        return applySingleMatchBounded(original, match.spans.first(), newStr, path, maxBytes) to 1
    }

    private fun findMatchesBounded(text: String, needle: String, maxMatches: Int): MatchPlan? {
        val spans = mutableListOf<MatchSpan>()
        val lines = mutableListOf<Int>()
        var line = 1; var scanPos = 0; var hasMore = false
        var idx = text.indexOf(needle, 0)
        while (idx >= 0) {
            if (spans.size >= maxMatches) { hasMore = true; break }
            while (scanPos < idx) { if (text[scanPos] == '\n') line++; scanPos++ }
            spans += MatchSpan(idx, idx + needle.length, containsCrlfInRange(text, idx, idx + needle.length))
            if (lines.size < 8) lines += line
            idx = text.indexOf(needle, idx + needle.length)
        }
        return if (spans.isEmpty()) null else MatchPlan(spans, lines, hasMore)
    }

    private fun findCrlfSpanMatchesBounded(text: String, needle: String, maxMatches: Int): MatchPlan? {
        if ('\r' !in text && '\r' !in needle) return null
        val (normText, origOffset) = normalizeCrlfWithOffsets(text)
        val normPlan = findMatchesBounded(normText, needle.replace("\r\n", "\n"), maxMatches) ?: return null
        val mapped = normPlan.spans.map { sp ->
            val origStart = origOffset[sp.start]; val origEnd = origOffset[sp.endExclusive]
            MatchSpan(origStart, origEnd, containsCrlfInRange(text, origStart, origEnd))
        }
        return MatchPlan(mapped, normPlan.firstMatchLines, normPlan.hasMore)
    }

    private fun normalizeCrlfWithOffsets(text: String): Pair<String, IntArray> {
        val normBuf = StringBuilder(text.length)
        val origOffset = IntArray(text.length + 1)
        var nLen = 0; var i = 0
        while (i < text.length) {
            origOffset[nLen] = i
            if (text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n') { normBuf.append('\n'); i += 2 }
            else { normBuf.append(text[i]); i++ }
            nLen++
        }
        origOffset[nLen] = text.length
        return normBuf.toString() to origOffset
    }

    private fun applySingleMatchBounded(original: String, sp: MatchSpan, newStr: String, path: String, maxBytes: Long): String {
        val rep = replacementForSpan(newStr, sp.usesCrlf)
        val projected = utf8ByteLength(original, 0, sp.start) + utf8ByteLength(rep) + utf8ByteLength(original, sp.endExclusive, original.length)
        if (projected > maxBytes) throw tooLargeEditError(path, maxBytes)
        return StringBuilder(original.length - (sp.endExclusive - sp.start) + rep.length).apply {
            append(original, 0, sp.start); append(rep); append(original, sp.endExclusive, original.length)
        }.toString()
    }

    private fun replaceAllBounded(original: String, needle: String, newStr: String, path: String, maxBytes: Long): Pair<String, Int>? {
        var idx = original.indexOf(needle, 0)
        if (idx < 0) return null
        val repRawBytes = utf8ByteLength(newStr)
        val repCrlf by lazy { replacementForSpan(newStr, usesCrlf = true) }
        val repCrlfBytes by lazy { utf8ByteLength(repCrlf) }
        val sb = StringBuilder(minOf(original.length, maxBytes.toInt()))
        var runningUtf8 = 0L; var cursor = 0; var count = 0
        while (idx >= 0) {
            val usesCrlf = containsCrlfInRange(original, idx, idx + needle.length)
            runningUtf8 += utf8ByteLength(original, cursor, idx) + if (usesCrlf) repCrlfBytes else repRawBytes
            if (runningUtf8 > maxBytes) throw tooLargeEditError(path, maxBytes)
            sb.append(original, cursor, idx).append(if (usesCrlf) repCrlf else newStr)
            cursor = idx + needle.length; count++; idx = original.indexOf(needle, cursor)
        }
        runningUtf8 += utf8ByteLength(original, cursor, original.length)
        if (runningUtf8 > maxBytes) throw tooLargeEditError(path, maxBytes)
        return sb.append(original, cursor, original.length).toString() to count
    }

    private fun replaceAllCrlfBounded(original: String, needle: String, newStr: String, path: String, maxBytes: Long): Pair<String, Int>? {
        if ('\r' !in original && '\r' !in needle) return null
        val normNeedle = needle.replace("\r\n", "\n")
        val (normText, origOffset) = normalizeCrlfWithOffsets(original)
        var normIdx = normText.indexOf(normNeedle, 0)
        if (normIdx < 0) return null
        val repRawBytes = utf8ByteLength(newStr)
        val repCrlf by lazy { replacementForSpan(newStr, usesCrlf = true) }
        val repCrlfBytes by lazy { utf8ByteLength(repCrlf) }
        val sb = StringBuilder(minOf(original.length, maxBytes.toInt()))
        var runningUtf8 = 0L; var cursor = 0; var count = 0
        while (normIdx >= 0) {
            val origStart = origOffset[normIdx]; val origEnd = origOffset[normIdx + normNeedle.length]
            val usesCrlf = containsCrlfInRange(original, origStart, origEnd)
            runningUtf8 += utf8ByteLength(original, cursor, origStart) + if (usesCrlf) repCrlfBytes else repRawBytes
            if (runningUtf8 > maxBytes) throw tooLargeEditError(path, maxBytes)
            sb.append(original, cursor, origStart).append(if (usesCrlf) repCrlf else newStr)
            cursor = origEnd; count++; normIdx = normText.indexOf(normNeedle, normIdx + normNeedle.length)
        }
        runningUtf8 += utf8ByteLength(original, cursor, original.length)
        if (runningUtf8 > maxBytes) throw tooLargeEditError(path, maxBytes)
        return sb.append(original, cursor, original.length).toString() to count
    }

    private fun replacementForSpan(newStr: String, usesCrlf: Boolean): String =
        if (usesCrlf && '\n' in newStr && "\r\n" !in newStr) newStr.replace("\n", "\r\n") else newStr

    private fun containsCrlfInRange(text: String, start: Int, endExclusive: Int): Boolean {
        val limit = (endExclusive - 1).coerceAtMost(text.length - 1)
        var i = start.coerceAtLeast(0)
        while (i < limit) { if (text[i] == '\r' && text[i + 1] == '\n') return true; i++ }
        return false
    }

    private fun tooLargeEditError(path: String, maxBytes: Long): PatchException = PatchException(
        code = PatchErrorCodes.PATCH_TOO_LARGE,
        message = "Edited content for '$path' exceeds maximum editable file size ($maxBytes bytes).",
        path = path,
    )

    private fun notFoundError(content: String, needle: String, path: String): PatchException {
        val firstNonBlank = needle.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        val hint = if (firstNonBlank == null) {
            "Inspect the file with read_file to confirm exact whitespace and indentation."
        } else {
            val hit = content.lines().indexOfFirst { it.contains(firstNonBlank) }
            if (hit >= 0) "First line fragment appears near line ${hit + 1}; use read_file(start_line=${maxOf(1, hit - 3)}, limit=40) to inspect exact lines."
            else "Use read_file or grep to verify exact text before calling edit_file."
        }
        return PatchException(
            code = PatchErrorCodes.EDIT_TARGET_NOT_FOUND,
            message = "Could not find exact 'old_string' in '$path'.",
            path = path,
            hint = hint,
        )
    }
}
