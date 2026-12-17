package cc.noharry.agent.kit.workspace

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsSearchOptions
import cc.noharry.agent.vfs.VfsSearchResult
import cc.noharry.agent.vfs.VfsWriteMode
import cc.noharry.agent.vfs.VfsWriteResult

/** Operation performed by a workspace adapter when resolving a model-supplied path. */
@ExperimentalAgentRuntimeApi
enum class WorkspacePathOperation { LIST, READ, SEARCH, WRITE }

/** Result of resolving a model-supplied path into a canonical VFS path. */
@ExperimentalAgentRuntimeApi
sealed interface WorkspacePathResolution {
    data class Resolved(val vfsPath: String) : WorkspacePathResolution
    data class Rejected(val code: String, val message: String, val hint: String? = null) : WorkspacePathResolution
}

/** Optional host-supplied path resolver mapping relative or host paths into one canonical VFS namespace. */
@ExperimentalAgentRuntimeApi
fun interface WorkspacePathResolver {
    fun resolve(rawPath: String?, operation: WorkspacePathOperation): WorkspacePathResolution
}

/** Read-before-write optimistic revision guard tracking full file reads per virtual workspace. */
@ExperimentalAgentRuntimeApi
class VirtualWorkspaceReadGuard {
    private val lock = KitReentrantLock()
    private val reads = linkedMapOf<String, ReadState>()

    fun record(path: String, revision: String?, fullRead: Boolean) {
        lock.withLock {
            reads[path] = if (fullRead) ReadState.Full(revision) else ReadState.Partial
        }
    }

    fun checkForWrite(path: String): ReadGuardDecision = lock.withLock {
        when (val state = reads[path]) {
            is ReadState.Full -> ReadGuardDecision.Allowed(state.revision)
            ReadState.Partial -> ReadGuardDecision.Denied(
                RuntimeErrorCode.WORKSPACE_FULL_READ_REQUIRED.wireCode,
                "Read the full file before editing or overwriting it.",
            )
            null -> ReadGuardDecision.Denied(
                RuntimeErrorCode.WORKSPACE_READ_REQUIRED.wireCode,
                "Read the file before editing or overwriting it.",
            )
        }
    }

    fun clear() = lock.withLock { reads.clear() }
}

/** Decision returned by [VirtualWorkspaceReadGuard.checkForWrite]. */
@ExperimentalAgentRuntimeApi
sealed interface ReadGuardDecision {
    data class Allowed(val expectedRevision: String?) : ReadGuardDecision
    data class Denied(val code: String, val message: String) : ReadGuardDecision
}

private sealed interface ReadState {
    data class Full(val revision: String?) : ReadState
    data object Partial : ReadState
}

/**
 * Pure-KMP Ring-2 virtual workspace adapter composing [VfsFileSystem], [WorkspacePathResolver], and
 * [VirtualWorkspaceReadGuard] with zero Format 4 or legacy runtime kernel coupling.
 */
@ExperimentalAgentRuntimeApi
class VirtualWorkspaceAdapter(
    val fileSystem: VfsFileSystem,
    val pathResolver: WorkspacePathResolver = defaultWorkspacePathResolver(),
    val readGuard: VirtualWorkspaceReadGuard = VirtualWorkspaceReadGuard(),
) {
    suspend fun list(rawPath: String?): VfsListResult {
        val resolved = pathResolver.resolve(rawPath, WorkspacePathOperation.LIST)
        return when (resolved) {
            is WorkspacePathResolution.Resolved -> fileSystem.list(resolved.vfsPath)
            is WorkspacePathResolution.Rejected -> VfsListResult.Error(resolved.code, resolved.message)
        }
    }

    suspend fun read(rawPath: String?, offset: Long = 0L, maxBytes: Int = DEFAULT_READ_BYTES): VfsReadResult {
        val resolved = pathResolver.resolve(rawPath, WorkspacePathOperation.READ)
        if (resolved is WorkspacePathResolution.Rejected) {
            return VfsReadResult.Error(resolved.code, resolved.message)
        }
        val path = (resolved as WorkspacePathResolution.Resolved).vfsPath
        val result = fileSystem.read(path, offset = offset, maxBytes = maxBytes)
        if (result is VfsReadResult.Found) {
            val fullRead = offset == 0L && result.bytesRead.toLong() >= result.totalBytes
            readGuard.record(path, result.revision, fullRead)
        }
        return result
    }

    suspend fun search(
        rawPath: String?,
        query: String,
        options: VfsSearchOptions = VfsSearchOptions(),
        maxMatches: Int = DEFAULT_SEARCH_MAX_MATCHES,
        maxScanBytes: Long = DEFAULT_SEARCH_MAX_SCAN_BYTES,
    ): VfsSearchResult {
        val resolved = pathResolver.resolve(rawPath, WorkspacePathOperation.SEARCH)
        return when (resolved) {
            is WorkspacePathResolution.Resolved -> fileSystem.search(resolved.vfsPath, query, options, maxMatches, maxScanBytes)
            is WorkspacePathResolution.Rejected -> VfsSearchResult.Error(resolved.code, resolved.message)
        }
    }

    suspend fun write(
        rawPath: String?,
        content: String,
        mode: VfsWriteMode = VfsWriteMode.OVERWRITE,
        requirePriorRead: Boolean = false,
    ): VfsWriteResult {
        val resolved = pathResolver.resolve(rawPath, WorkspacePathOperation.WRITE)
        if (resolved is WorkspacePathResolution.Rejected) {
            return VfsWriteResult.Error(resolved.code, resolved.message)
        }
        val path = (resolved as WorkspacePathResolution.Resolved).vfsPath
        val expectedRevision = if (requirePriorRead) {
            when (val guard = readGuard.checkForWrite(path)) {
                is ReadGuardDecision.Allowed -> guard.expectedRevision
                is ReadGuardDecision.Denied -> return VfsWriteResult.Error(guard.code, guard.message)
            }
        } else {
            null
        }
        val written = fileSystem.write(path, content, mode = mode, expectedRevision = expectedRevision)
        if (written is VfsWriteResult.Written) {
            readGuard.record(path, written.revision, fullRead = true)
        }
        return written
    }

    companion object {
        const val DEFAULT_READ_BYTES: Int = 64 * 1024
        const val DEFAULT_SEARCH_MAX_MATCHES: Int = 200
        const val DEFAULT_SEARCH_MAX_SCAN_BYTES: Long = 1024L * 1024L

        fun defaultWorkspacePathResolver(): WorkspacePathResolver = WorkspacePathResolver { rawPath, _ ->
            val trimmed = rawPath?.trim().orEmpty()
            val normalized = when {
                trimmed.isEmpty() || trimmed == "." -> "/"
                trimmed.startsWith("/") -> trimmed
                else -> "/$trimmed"
            }
            if (".." in normalized.split('/')) {
                WorkspacePathResolution.Rejected(
                    RuntimeErrorCode.INVALID_WORKSPACE_PATH.wireCode,
                    "Path must not traverse parent directories: '$rawPath'.",
                )
            } else {
                WorkspacePathResolution.Resolved(normalized)
            }
        }
    }
}
