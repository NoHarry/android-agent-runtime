@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Multiplatform Codex/V4A patch parser supporting add, delete, update, move, anchored, and unified hunks. */
@ExperimentalAgentRuntimeApi
object ApplyPatchParser {
    private const val BEGIN = "*** Begin Patch"
    private const val END = "*** End Patch"
    private const val ADD_PREFIX = "*** Add File: "
    private const val DELETE_PREFIX = "*** Delete File: "
    private const val UPDATE_PREFIX = "*** Update File: "
    private const val MOVE_PREFIX = "*** Move to: "
    private const val END_OF_FILE = "*** End of File"

    private val UNIFIED_HEADER_REGEX = Regex(
        """^@@\s+-(\d+)(?:,(\d+))?\s+\+(\d+)(?:,(\d+))?\s+@@(?:\s+(.*))?$""",
    )
    private val MALFORMED_UNIFIED_REGEX = Regex("""^@@\s+-\S.*\s+@@.*$""")

    fun parse(rawPatch: String, limits: PatchLimits = PatchLimits()): ParsedPatch {
        if (rawPatch.encodeToByteArray().size > limits.maxPatchBytes) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Patch exceeds maximum allowed size (${limits.maxPatchBytes} bytes).",
                hint = "Split the change into smaller patches.",
            )
        }
        val body = extractPatchBody(normalizeLines(rawPatch))
        val operations = parseOperations(body)
        validateOperationBounds(operations, limits)
        return ParsedPatch(operations)
    }

    private fun extractPatchBody(lines: List<String>): List<String> {
        val start = lines.indexOfFirst { it.trim() == BEGIN }
        if (start < 0) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Patch must begin with '$BEGIN'.",
                hint = "Wrap patch operations between '$BEGIN' and '$END'.",
            )
        }
        val end = lines.indexOfLast { it.trim() == END }
        if (end <= start) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Patch must end with '$END'.",
                hint = "Terminate the patch with a '$END' line.",
            )
        }
        return lines.subList(start + 1, end)
    }

    private fun validateOperationBounds(operations: List<PatchOperation>, limits: PatchLimits) {
        if (operations.isEmpty()) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Patch contains no file operations.",
                hint = "Include at least one '*** Add File:', '*** Update File:', or '*** Delete File:' section.",
            )
        }
        if (operations.size > limits.maxOperations) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Patch contains ${operations.size} file operations (maximum is ${limits.maxOperations}).",
                hint = "Split the change into smaller patches.",
            )
        }
        val totalHunks = operations.sumOf { (it as? PatchOperation.UpdateFile)?.hunks?.size ?: 0 }
        if (totalHunks > limits.maxHunks) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Patch contains $totalHunks hunks (maximum is ${limits.maxHunks}).",
                hint = "Split the change into smaller patches.",
            )
        }
    }

    private fun normalizeLines(raw: String): List<String> =
        raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")

    private fun parseOperations(body: List<String>): List<PatchOperation> {
        val ops = mutableListOf<PatchOperation>()
        var i = 0
        while (i < body.size) {
            val line = body[i]
            when {
                line.isBlank() -> i++
                line.startsWith(ADD_PREFIX) -> parseAdd(body, i).let { (op, next) -> ops += op; i = next }
                line.startsWith(DELETE_PREFIX) -> {
                    ops += PatchOperation.DeleteFile(requireNonBlankPath(line.removePrefix(DELETE_PREFIX)))
                    i++
                }
                line.startsWith(UPDATE_PREFIX) -> parseUpdate(body, i).let { (op, next) -> ops += op; i = next }
                else -> throw PatchException(
                    code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                    message = "Unexpected patch directive at line ${i + 1}: $line",
                    hint = "Expected '*** Add File:', '*** Update File:', or '*** Delete File:'.",
                )
            }
        }
        return ops
    }

    private fun parseAdd(body: List<String>, start: Int): Pair<PatchOperation.AddFile, Int> {
        val path = requireNonBlankPath(body[start].removePrefix(ADD_PREFIX))
        val added = mutableListOf<String>()
        var i = start + 1
        while (i < body.size && !isOperationHeader(body[i])) {
            val line = body[i]
            if (!line.startsWith("+")) {
                throw PatchException(
                    code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                    message = "Add File '$path' expects '+' lines, got: $line",
                    path = path,
                    hint = "Prefix every added file line with '+'.",
                )
            }
            added += line.substring(1)
            i++
        }
        return PatchOperation.AddFile(path, added) to i
    }

    private fun parseUpdate(body: List<String>, start: Int): Pair<PatchOperation.UpdateFile, Int> {
        val path = requireNonBlankPath(body[start].removePrefix(UPDATE_PREFIX))
        var i = start + 1
        var moveTo: String? = null
        if (i < body.size && body[i].startsWith(MOVE_PREFIX)) {
            moveTo = requireNonBlankPath(body[i].removePrefix(MOVE_PREFIX))
            i++
        }
        val (hunks, next) = parseHunks(body, i, path)
        if (hunks.isEmpty() && moveTo == null) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Update File '$path' has no hunks or move target.",
                path = path,
                hint = "Add at least one '@@' hunk or a '*** Move to:' directive.",
            )
        }
        return PatchOperation.UpdateFile(path, moveTo, hunks) to next
    }

    private fun parseHunks(body: List<String>, start: Int, path: String): Pair<List<PatchHunk>, Int> {
        val hunks = mutableListOf<PatchHunk>()
        var i = start
        while (i < body.size && !isOperationHeader(body[i])) {
            val header = if (body[i].startsWith("@@")) parseHunkHeader(body[i++], path) else HunkHeader.Unanchored
            val (hunk, next) = parseSingleHunk(body, i, header, path)
            hunks += hunk
            i = next
        }
        return hunks to i
    }

    private fun parseHunkHeader(line: String, path: String): HunkHeader {
        val trimmed = line.trim()
        if (trimmed == "@@") return HunkHeader.Unanchored
        UNIFIED_HEADER_REGEX.matchEntire(trimmed)?.let { return parseUnifiedRange(it, trimmed, path) }
        if (MALFORMED_UNIFIED_REGEX.matches(trimmed)) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_INVALID_HEADER,
                message = "Malformed unified hunk header '$trimmed' in '$path'.",
                path = path,
                hint = "Use '@@ -oldStart,oldCount +newStart,newCount @@' or a plain '@@ <anchor>'.",
            )
        }
        val anchorText = line.removePrefix("@@").trim()
        return if (anchorText.isEmpty()) HunkHeader.Unanchored else HunkHeader.Anchor(anchorText)
    }

    private fun parseUnifiedRange(unified: MatchResult, trimmed: String, path: String): HunkHeader.UnifiedRange {
        val oldStart = unified.groupValues[1].toIntOrNull()
        val oldCount = unified.groupValues[2].ifEmpty { "1" }.toIntOrNull()
        val newStart = unified.groupValues[3].toIntOrNull()
        val newCount = unified.groupValues[4].ifEmpty { "1" }.toIntOrNull()
        if (oldStart == null || oldCount == null || newStart == null || newCount == null) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_INVALID_HEADER,
                message = "Invalid unified hunk header '$trimmed' in '$path'.",
                path = path,
                hint = "Use '@@ -oldStart,oldCount +newStart,newCount @@' or '@@ <anchor line>'.",
            )
        }
        val anchor = unified.groupValues[5].trim().ifEmpty { null }
        return HunkHeader.UnifiedRange(oldStart, oldCount, newStart, newCount, anchor)
    }

    private fun parseSingleHunk(body: List<String>, start: Int, header: HunkHeader, path: String): Pair<PatchHunk, Int> {
        val hunkLines = mutableListOf<HunkLine>()
        var eof = false
        var i = start
        while (i < body.size && !isOperationHeader(body[i]) && !body[i].startsWith("@@")) {
            val raw = body[i]
            if (raw.trim() == END_OF_FILE) { eof = true; i++; break }
            hunkLines += parseHunkLine(raw, path)
            i++
        }
        if (hunkLines.isEmpty()) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Empty hunk in Update File '$path'.",
                path = path,
                hint = "Each '@@' hunk must contain context (' '), removed ('-'), or added ('+') lines.",
            )
        }
        return PatchHunk(header, hunkLines, eof) to i
    }

    private fun parseHunkLine(raw: String, path: String): HunkLine = when {
        raw.isEmpty() -> HunkLine(HunkLineKind.CONTEXT, "")
        raw[0] == ' ' -> HunkLine(HunkLineKind.CONTEXT, raw.substring(1))
        raw[0] == '-' -> HunkLine(HunkLineKind.REMOVE, raw.substring(1))
        raw[0] == '+' -> HunkLine(HunkLineKind.ADD, raw.substring(1))
        else -> throw PatchException(
            code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
            message = "Invalid hunk line in '$path': $raw",
            path = path,
            hint = "Hunk lines must begin with ' ' (context), '-' (remove), or '+' (add).",
        )
    }

    private fun isOperationHeader(line: String): Boolean =
        line.startsWith(ADD_PREFIX) || line.startsWith(DELETE_PREFIX) || line.startsWith(UPDATE_PREFIX)

    private fun requireNonBlankPath(raw: String): String {
        if (raw.isBlank()) {
            throw PatchException(code = PatchErrorCodes.PATCH_SYNTAX_ERROR, message = "Patch file path must not be empty.")
        }
        return raw
    }
}
