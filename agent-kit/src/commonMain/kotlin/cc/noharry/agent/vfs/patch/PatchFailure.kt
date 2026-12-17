@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Stable machine-readable error codes for structured `apply_patch` and `edit_file` planning and execution. */
@ExperimentalAgentRuntimeApi
object PatchErrorCodes {
    const val PATCH_SYNTAX_ERROR = "PATCH_SYNTAX_ERROR"
    const val PATCH_INVALID_HEADER = "PATCH_INVALID_HEADER"
    const val PATCH_CONTEXT_MISMATCH = "PATCH_CONTEXT_MISMATCH"
    const val PATCH_CONTEXT_AMBIGUOUS = "PATCH_CONTEXT_AMBIGUOUS"
    const val PATCH_TARGET_EXISTS = "PATCH_TARGET_EXISTS"
    const val PATCH_DUPLICATE_TARGET = "PATCH_DUPLICATE_TARGET"
    const val PATCH_PARENT_CHILD_CONFLICT = "PATCH_PARENT_CHILD_CONFLICT"
    const val PATCH_CONCURRENT_MODIFICATION = "PATCH_CONCURRENT_MODIFICATION"
    const val PATCH_INVALID_UTF8 = "PATCH_INVALID_UTF8"
    const val PATCH_TOO_LARGE = "PATCH_TOO_LARGE"
    const val PATCH_ROLLBACK_FAILED = "PATCH_ROLLBACK_FAILED"
    const val PATCH_IO_FAILED = "PATCH_IO_FAILED"
    const val EDIT_TARGET_NOT_FOUND = "EDIT_TARGET_NOT_FOUND"
    const val EDIT_AMBIGUOUS_MATCH = "EDIT_AMBIGUOUS_MATCH"
}

/** Typed domain rejection thrown during patch parsing, hunk resolution, or bounded text edit planning. */
@ExperimentalAgentRuntimeApi
class PatchException(
    val code: String,
    override val message: String,
    val path: String? = null,
    val hint: String? = null,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** Bounded size and operation ceilings enforced across platforms by the shared editing engine. */
@ExperimentalAgentRuntimeApi
data class PatchLimits(
    val maxPatchBytes: Int = 2 * 1024 * 1024,
    val maxOperations: Int = 128,
    val maxHunks: Int = 512,
    val maxFileBytes: Long = 4L * 1024L * 1024L,
    val maxTotalPlannedBytes: Long = 16L * 1024L * 1024L,
    val maxDiffPreviewChars: Int = 8_192,
)
