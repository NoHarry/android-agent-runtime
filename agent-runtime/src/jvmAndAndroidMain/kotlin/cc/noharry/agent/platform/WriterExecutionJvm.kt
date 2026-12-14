package cc.noharry.agent.platform

import java.util.concurrent.LinkedBlockingQueue

actual fun createSingleThreadWriterExecution(name: String): WriterExecution =
    JvmSingleThreadWriterExecution(name)

private class JvmSingleThreadWriterExecution(
    private val name: String,
) : WriterExecution {
    private val stateLock = PlatformReentrantLock()
    private val queue = LinkedBlockingQueue<() -> Unit>()
    private var closed = false
    private val workerThread = Thread(::runLoop, name).apply {
        isDaemon = true
        start()
    }

    override fun submit(task: () -> Unit) {
        stateLock.withLock {
            check(!closed) { "WriterExecution '$name' is closed." }
            queue.put(task)
        }
    }

    override fun isWriterThread(): Boolean = Thread.currentThread() === workerThread

    override fun close() {
        val shouldStop = stateLock.withLock {
            if (closed) {
                false
            } else {
                closed = true
                queue.put(SHUTDOWN_SENTINEL)
                true
            }
        }
        if (shouldStop && !isWriterThread()) {
            joinWorker()
        }
    }

    private fun runLoop() {
        while (true) {
            val task = try {
                queue.take()
            } catch (_: InterruptedException) {
                if (stateLock.withLock { closed }) break else continue
            }
            if (task === SHUTDOWN_SENTINEL) break
            try {
                task()
            } catch (_: Throwable) {
                // Keep writer loop alive so subsequent tasks and shutdown complete cleanly.
            }
        }
    }

    private fun joinWorker() {
        var interrupted = false
        while (workerThread.isAlive) {
            try {
                workerThread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private val SHUTDOWN_SENTINEL: () -> Unit = {}
