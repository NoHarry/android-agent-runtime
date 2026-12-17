package cc.noharry.agent.mcp.tasks

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Suspending persistence SPI for [FileMcpTaskStore] — pure-KMP with zero `Thread.sleep` or blocking lock registries.
 */
interface McpTaskPersistencePort {
    suspend fun readBytes(): ByteArray?
    suspend fun writeBytesAtomically(bytes: ByteArray)
    suspend fun cleanupStaleTempFiles() {}
}

/** Coroutine-safe in-memory [McpTaskPersistencePort] default for tests and ephemeral hosts. */
class InMemoryMcpTaskPersistencePort(initialBytes: ByteArray? = null) : McpTaskPersistencePort {
    internal val transactionMutex = Mutex()
    private val mutex = Mutex()
    private var bytes: ByteArray? = initialBytes?.copyOf()

    override suspend fun readBytes(): ByteArray? = mutex.withLock { bytes?.copyOf() }

    override suspend fun writeBytesAtomically(bytes: ByteArray) = mutex.withLock {
        this.bytes = bytes.copyOf()
    }
}

internal expect fun defaultMcpTaskPersistencePort(rootDir: String, fileName: String): McpTaskPersistencePort

internal expect fun canonicalizeTaskStorePath(path: String): String
