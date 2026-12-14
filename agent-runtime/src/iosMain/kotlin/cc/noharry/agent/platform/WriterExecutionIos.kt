package cc.noharry.agent.platform

import kotlinx.cinterop.COpaque
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toCPointer
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_specific
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_set_specific
import platform.darwin.dispatch_sync

actual fun createSingleThreadWriterExecution(name: String): WriterExecution =
    IosSerialWriterExecution(name)

@OptIn(ExperimentalForeignApi::class)
private class IosSerialWriterExecution(
    private val name: String,
) : WriterExecution {
    private val stateLock = PlatformReentrantLock()
    private val queue = checkNotNull(dispatch_queue_create(name, null)) {
        "Failed to create serial dispatch queue '$name'."
    }
    private val queueTag = nextQueueTag().toCPointer<COpaque>()
    private var closed = false

    init {
        dispatch_queue_set_specific(queue, queueTag, queueTag, null)
    }

    override fun submit(task: () -> Unit) {
        stateLock.withLock {
            check(!closed) { "WriterExecution '$name' is closed." }
            dispatch_async(queue) {
                try {
                    task()
                } catch (_: Throwable) {
                    // Keep serial writer queue alive so subsequent tasks and close() complete cleanly.
                }
            }
        }
    }

    override fun isWriterThread(): Boolean =
        dispatch_get_specific(queueTag) == queueTag

    override fun close() {
        val shouldDrain = stateLock.withLock {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (shouldDrain && !isWriterThread()) {
            dispatch_sync(queue) {}
        }
    }

    private companion object {
        private val idLock = PlatformReentrantLock()
        private var nextId = 0L

        private fun nextQueueTag(): Long = idLock.withLock {
            nextId += 1L
            nextId
        }
    }
}
