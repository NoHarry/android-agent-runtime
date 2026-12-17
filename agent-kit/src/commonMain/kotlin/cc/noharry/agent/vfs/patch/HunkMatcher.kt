@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Pure multiplatform UTF-8 validation and Codex/V4A hunk matching & line-ending-preserving application. */
@ExperimentalAgentRuntimeApi
object HunkApplier {
    private data class RawLine(val text: String, val ending: String, val added: Boolean = false)

    fun decodeUtf8Strict(bytes: ByteArray, path: String, rejectBinaryNul: Boolean = false): String {
        if (rejectBinaryNul && bytes.take(8_192).any { it == 0.toByte() }) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_INVALID_UTF8,
                message = "Cannot edit binary file '$path'.",
                path = path,
            )
        }
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_INVALID_UTF8,
                message = "File '$path' is not valid UTF-8 text and cannot be patched.",
                path = path,
                cause = e,
            )
        }
    }

    fun decodeUtf8BestEffort(bytes: ByteArray): String? =
        if (bytes.take(8_192).any { it == 0.toByte() }) null
        else runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()

    fun applyHunks(
        raw: String,
        hunks: List<PatchHunk>,
        path: String,
        maxFileBytes: Long = PatchLimits().maxFileBytes,
    ): AppliedHunksResult {
        val working = parseRawLines(raw).toMutableList()
        val defaultEnding = working.firstOrNull { it.ending.isNotEmpty() }?.ending ?: "\n"
        val hadTrailingNewline = raw.endsWith("\n") || raw.endsWith("\r")
        var cursor = 0
        var cumulativeDelta = 0
        var added = 0
        var removed = 0
        for (hunk in hunks) {
            val expected = hunk.lines.filter { it.kind != HunkLineKind.ADD }.map { it.text }
            val matchIndex = locateUniqueHunk(working.map { it.text }, expected, hunk, cursor, cumulativeDelta, path)
            val replacement = replaceHunkLines(working, matchIndex, expected.size, hunk, defaultEnding)
            val hunkAdded = hunk.lines.count { it.kind == HunkLineKind.ADD }
            val hunkRemoved = hunk.lines.count { it.kind == HunkLineKind.REMOVE }
            cumulativeDelta += hunkAdded - hunkRemoved
            cursor = matchIndex + replacement.size
            added += hunkAdded
            removed += hunkRemoved
        }
        if (working.lastOrNull()?.added == true && !hadTrailingNewline) {
            working[working.lastIndex] = working.last().copy(ending = "")
        }
        val renderedBytes = renderRawLines(working, defaultEnding).encodeToByteArray()
        if (renderedBytes.size.toLong() > maxFileBytes) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Patched file '$path' exceeds maximum editable file size ($maxFileBytes bytes).",
                path = path,
            )
        }
        return AppliedHunksResult(renderedBytes, added, removed)
    }

    private fun replaceHunkLines(
        working: MutableList<RawLine>,
        matchIndex: Int,
        expectedCount: Int,
        hunk: PatchHunk,
        defaultEnding: String,
    ): List<RawLine> {
        val removedLines = List(expectedCount) { working.removeAt(matchIndex) }
        val hunkEnding = removedLines.firstOrNull { it.ending.isNotEmpty() }?.ending ?: defaultEnding
        val original = removedLines.iterator()
        val replacement = hunk.lines.mapNotNull { line ->
            when (line.kind) {
                HunkLineKind.CONTEXT -> original.next()
                HunkLineKind.REMOVE -> { original.next(); null }
                HunkLineKind.ADD -> RawLine(line.text, hunkEnding, added = true)
            }
        }
        working.addAll(matchIndex, replacement)
        return replacement
    }

    private fun renderRawLines(working: List<RawLine>, defaultEnding: String): String = buildString {
        working.forEachIndexed { index, line ->
            append(line.text).append(line.ending)
            if (line.ending.isEmpty() && index < working.lastIndex) append(defaultEnding)
        }
    }

    private fun parseRawLines(raw: String): List<RawLine> {
        if (raw.isEmpty()) return emptyList()
        val lines = mutableListOf<RawLine>()
        var i = 0
        while (i < raw.length) {
            val start = i
            while (i < raw.length && raw[i] != '\n' && raw[i] != '\r') i++
            val text = raw.substring(start, i)
            val ending = when {
                i >= raw.length -> ""
                raw[i] == '\r' && i + 1 < raw.length && raw[i + 1] == '\n' -> { i += 2; "\r\n" }
                else -> { val c = raw[i].toString(); i += 1; c }
            }
            lines += RawLine(text, ending)
        }
        return lines
    }

    private fun locateUniqueHunk(
        lines: List<String>,
        expected: List<String>,
        hunk: PatchHunk,
        cursor: Int,
        cumulativeDelta: Int,
        path: String,
    ): Int = when (val header = hunk.header) {
        HunkHeader.Unanchored -> locateContextual(lines, expected, cursor, hunk.endOfFile, "none", null, path)
        is HunkHeader.Anchor -> locateAnchored(lines, expected, header.text, cursor, hunk.endOfFile, path)
        is HunkHeader.UnifiedRange -> locateUnifiedRange(lines, expected, header, cursor, cumulativeDelta, hunk.endOfFile, path)
    }

    private fun locateAnchored(
        lines: List<String>,
        expected: List<String>,
        anchorText: String,
        cursor: Int,
        endOfFile: Boolean,
        path: String,
    ): Int {
        val anchorIdx = (cursor until lines.size).firstOrNull { lines[it].trim() == anchorText }
            ?: throw PatchException(
                code = PatchErrorCodes.PATCH_INVALID_HEADER,
                message = "Patch header '@@ $anchorText' not found in '$path'.",
                path = path,
                hint = "Verify the exact anchor line in '$path' with read_file, or omit the anchor and provide unique context lines.",
            )
        val start = anchorIdx + 1
        if (expected.isEmpty()) {
            if (endOfFile) return lines.size
            if ((start until lines.size).any { lines[it].trim() == anchorText }) {
                throw PatchException(
                    code = PatchErrorCodes.PATCH_CONTEXT_AMBIGUOUS,
                    message = "Ambiguous insertion anchor '@@ $anchorText' in '$path'.",
                    path = path,
                    hint = "Include surrounding context lines so the insertion point matches uniquely.",
                )
            }
            return start
        }
        return locateContextual(lines, expected, start, endOfFile, anchorText, start + 1, path)
    }

    private fun locateUnifiedRange(
        lines: List<String>,
        expected: List<String>,
        header: HunkHeader.UnifiedRange,
        cursor: Int,
        cumulativeDelta: Int,
        endOfFile: Boolean,
        path: String,
    ): Int {
        val label = header.display()
        if (expected.isEmpty()) return locateUnifiedInsertion(lines, header, cursor, cumulativeDelta, endOfFile, label, path)
        if (endOfFile) return locateContextual(lines, expected, cursor, true, label, lines.size, path)
        val hintIdx = ((header.oldStart.toLong() - 1L).coerceAtLeast(0L) + cumulativeDelta.toLong())
            .coerceIn(0L, lines.size.toLong()).toInt()
        val exactAll = findAllInRange(lines, expected, cursor) { a, b -> a == b }
        if (exactAll.size == 1) return exactAll.single()
        if (exactAll.size > 1) {
            resolveAmbiguousWithOptionalAnchor(lines, exactAll, header.anchor, cursor)?.let { return it }
            throw ambiguousError(path, exactAll, label)
        }
        return locateContextual(lines, expected, cursor, false, label, hintIdx + 1, path)
    }

    private fun locateUnifiedInsertion(
        lines: List<String>,
        header: HunkHeader.UnifiedRange,
        cursor: Int,
        cumulativeDelta: Int,
        endOfFile: Boolean,
        label: String,
        path: String,
    ): Int {
        if (header.oldCount != 0) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
                message = "Unified header '$label' expects ${header.oldCount} old lines in '$path', but hunk has none.",
                path = path,
            )
        }
        if (endOfFile) return lines.size
        val pos = if (header.oldStart == 0) 0L else header.oldStart.toLong() + cumulativeDelta.toLong()
        if (pos < cursor.toLong() || pos > lines.size.toLong()) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
                message = "Unified insertion header '$label' targets line $pos outside valid range $cursor..${lines.size} in '$path'.",
                path = path,
                hint = "Include surrounding context lines or verify the line numbers in '$path' with read_file.",
            )
        }
        return pos.toInt()
    }

    private fun resolveAmbiguousWithOptionalAnchor(
        lines: List<String>,
        matches: List<Int>,
        anchor: String?,
        cursor: Int,
    ): Int? {
        if (anchor.isNullOrBlank()) return null
        val anchorIndices = (cursor until lines.size).filter { lines[it].trim() == anchor }
        if (anchorIndices.size != 1) return null
        return matches.filter { it > anchorIndices.single() }.singleOrNull()
    }

    private fun locateContextual(
        lines: List<String>,
        expected: List<String>,
        start: Int,
        endOfFile: Boolean,
        label: String,
        hintLine: Int?,
        path: String,
    ): Int {
        if (expected.isEmpty()) return lines.size
        if (endOfFile) return locateEof(lines, expected, start, path)
        val exact = findAllInRange(lines, expected, start) { a, b -> a == b }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) throw ambiguousError(path, exact, label)
        val trimmed = findAllInRange(lines, expected, start) { a, b -> a.trimEnd() == b.trimEnd() }
        if (trimmed.size == 1) return trimmed.single()
        if (trimmed.size > 1) throw ambiguousError(path, trimmed, label)
        val where = hintLine?.let { " near line $it" } ?: ""
        throw PatchException(
            code = PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
            message = "Patch hunk context not found in '$path'$where (header=$label).",
            path = path,
            hint = "Re-read '$path'$where with read_file and copy exact surrounding context lines.",
        )
    }

    private fun locateEof(lines: List<String>, expected: List<String>, start: Int, path: String): Int {
        val eofIdx = lines.size - expected.size
        if (eofIdx >= start && matchesAt(lines, expected, eofIdx) { a, b -> a == b }) return eofIdx
        if (eofIdx >= start && matchesAt(lines, expected, eofIdx) { a, b -> a.trimEnd() == b.trimEnd() }) return eofIdx
        throw PatchException(
            code = PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
            message = "EOF patch hunk mismatch in '$path'.",
            path = path,
            hint = "Re-read the end of '$path' with read_file and verify the trailing lines.",
        )
    }

    private fun ambiguousError(path: String, matches: List<Int>, label: String): PatchException {
        val lineNumbers = matches.take(5).joinToString(", ") { (it + 1).toString() }
        return PatchException(
            code = PatchErrorCodes.PATCH_CONTEXT_AMBIGUOUS,
            message = "Patch hunk matched ${matches.size} locations in '$path' (lines $lineNumbers; header=$label).",
            path = path,
            hint = "Include additional surrounding context lines so the hunk matches exactly one location.",
        )
    }

    private fun findAllInRange(lines: List<String>, expected: List<String>, start: Int, eq: (String, String) -> Boolean): List<Int> {
        val maxStart = lines.size - expected.size
        if (maxStart < start) return emptyList()
        val matches = mutableListOf<Int>()
        for (i in start..maxStart) if (matchesAt(lines, expected, i, eq)) matches += i
        return matches
    }

    private fun matchesAt(lines: List<String>, expected: List<String>, offset: Int, eq: (String, String) -> Boolean): Boolean {
        for (j in expected.indices) if (!eq(lines[offset + j], expected[j])) return false
        return true
    }
}
