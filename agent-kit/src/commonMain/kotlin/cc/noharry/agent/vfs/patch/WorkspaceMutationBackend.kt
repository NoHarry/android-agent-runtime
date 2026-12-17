@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Narrow cross-platform mutation contract implemented by Desktop, Android, and iOS workspace backends. */
@ExperimentalAgentRuntimeApi
interface WorkspaceMutationBackend {
    val capabilities: Set<WorkspaceMutationCapability>

    fun readSnapshot(path: String, maxBytes: Long): WorkspaceFileSnapshot?

    fun commitBatch(plan: WorkspaceMutationPlan): WorkspaceMutationCommitResult
}

@ExperimentalAgentRuntimeApi
enum class WorkspaceMutationCapability {
    CONDITIONAL_WRITE,
    ATOMIC_MOVE,
    MULTI_FILE_ROLLBACK,
    POSIX_PERMISSIONS,
}

@ExperimentalAgentRuntimeApi
data class WorkspaceFileSnapshot(
    val path: String,
    val bytes: ByteArray,
    val sha256Hex: String,
    val revision: String? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is WorkspaceFileSnapshot &&
            path == other.path &&
            bytes.contentEquals(other.bytes) &&
            sha256Hex == other.sha256Hex &&
            revision == other.revision
        )

    override fun hashCode(): Int = listOf(path, bytes.contentHashCode(), sha256Hex, revision).hashCode()
}

@ExperimentalAgentRuntimeApi
data class WorkspaceMutationPlan(val mutations: List<WorkspaceFileMutation>)

@ExperimentalAgentRuntimeApi
sealed interface WorkspaceFileMutation {
    val path: String

    data class Create(override val path: String, val bytes: ByteArray) : WorkspaceFileMutation {
        override fun equals(other: Any?): Boolean = other is Create && path == other.path && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = 31 * path.hashCode() + bytes.contentHashCode()
    }

    data class Replace(override val path: String, val expectedSha256Hex: String, val bytes: ByteArray) : WorkspaceFileMutation {
        override fun equals(other: Any?): Boolean = other is Replace && path == other.path && expectedSha256Hex == other.expectedSha256Hex && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = 31 * (31 * path.hashCode() + expectedSha256Hex.hashCode()) + bytes.contentHashCode()
    }

    data class Delete(override val path: String, val expectedSha256Hex: String) : WorkspaceFileMutation

    data class Move(override val path: String, val destinationPath: String, val expectedSha256Hex: String) : WorkspaceFileMutation
}

@ExperimentalAgentRuntimeApi
sealed interface WorkspaceMutationCommitResult {
    data class Committed(val warnings: List<String> = emptyList()) : WorkspaceMutationCommitResult
    data class Conflict(val code: String, val message: String, val path: String? = null) : WorkspaceMutationCommitResult
    data class Indeterminate(val message: String) : WorkspaceMutationCommitResult
}
