@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Parsed Codex/V4A multi-file patch ready for validation and transactional application. */
@ExperimentalAgentRuntimeApi
data class ParsedPatch(val operations: List<PatchOperation>)

@ExperimentalAgentRuntimeApi
sealed interface PatchOperation {
    val path: String

    data class AddFile(override val path: String, val lines: List<String>) : PatchOperation

    data class DeleteFile(override val path: String) : PatchOperation

    data class UpdateFile(
        override val path: String,
        val moveTo: String?,
        val hunks: List<PatchHunk>,
    ) : PatchOperation
}

/** Typed `@@` hunk header supporting unanchored hunks, Codex/V4A line anchors, and unified-diff line ranges. */
@ExperimentalAgentRuntimeApi
sealed interface HunkHeader {
    data object Unanchored : HunkHeader

    data class Anchor(val text: String) : HunkHeader

    data class UnifiedRange(
        val oldStart: Int,
        val oldCount: Int,
        val newStart: Int,
        val newCount: Int,
        val anchor: String? = null,
    ) : HunkHeader

    fun display(): String = when (this) {
        Unanchored -> ""
        is Anchor -> text
        is UnifiedRange -> buildString {
            append('-').append(oldStart).append(',').append(oldCount)
            append(" +").append(newStart).append(',').append(newCount)
            if (!anchor.isNullOrBlank()) append(" @@ ").append(anchor)
        }
    }
}

@ExperimentalAgentRuntimeApi
data class PatchHunk(
    val header: HunkHeader = HunkHeader.Unanchored,
    val lines: List<HunkLine>,
    val endOfFile: Boolean = false,
)

@ExperimentalAgentRuntimeApi
enum class HunkLineKind { CONTEXT, REMOVE, ADD }

@ExperimentalAgentRuntimeApi
data class HunkLine(val kind: HunkLineKind, val text: String)

/** Pure result of applying parsed hunks to a single UTF-8 file's text. */
@ExperimentalAgentRuntimeApi
data class AppliedHunksResult(
    val bytes: ByteArray,
    val addedLines: Int,
    val removedLines: Int,
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is AppliedHunksResult &&
            bytes.contentEquals(other.bytes) &&
            addedLines == other.addedLines &&
            removedLines == other.removedLines
        )

    override fun hashCode(): Int =
        31 * (31 * bytes.contentHashCode() + addedLines) + removedLines
}

/** Pure result of planning a bounded `edit_file` replacement against a single UTF-8 file's text. */
@ExperimentalAgentRuntimeApi
data class PlannedTextEdit(
    val updatedText: String,
    val updatedBytes: ByteArray,
    val replacements: Int,
    val addedLines: Int,
    val removedLines: Int,
    val totalLines: Int,
    val diffPreview: String,
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is PlannedTextEdit &&
            updatedText == other.updatedText &&
            updatedBytes.contentEquals(other.updatedBytes) &&
            replacements == other.replacements &&
            addedLines == other.addedLines &&
            removedLines == other.removedLines &&
            totalLines == other.totalLines &&
            diffPreview == other.diffPreview
        )

    override fun hashCode(): Int =
        listOf(updatedText, updatedBytes.contentHashCode(), replacements, addedLines, removedLines, totalLines, diffPreview).hashCode()
}
