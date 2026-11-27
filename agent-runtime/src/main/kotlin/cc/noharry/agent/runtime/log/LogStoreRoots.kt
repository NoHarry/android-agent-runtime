package cc.noharry.agent.runtime.log

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import java.io.File
import kotlinx.coroutines.delay

/**
 * Whether a storage root is free to delete (`docs/design/log-as-source-detail.md` 5.6): a runtime's `close()` returns
 * before its log store has closed, so a host that deletes a root waits here first, after `closeAndJoin()` on the
 * runtimes it holds, for every store of this process on that root, or on a root under it, to finish closing (the store
 * of a run that ended, of a reader, of a sub-agent). A store still open after the wait is in use: its root must not be
 * deleted under it, where its writes would go into deleted files and be lost.
 */
@InternalAgentRuntimeApi
object LogStoreRoots {
    /** The roots, [dir] itself or under it, with a log store of this process open or still closing now. */
    fun busyUnder(dir: File): List<File> = ThreadLogs.busyUnder(dir)

    /** Waits up to [timeoutMillis] until no store is open or closing on [dir] or under it; the roots still busy then. */
    suspend fun awaitClosed(dir: File, timeoutMillis: Long = WAIT_MILLIS): List<File> {
        val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLI
        while (true) {
            val busy = busyUnder(dir)
            if (busy.isEmpty() || System.nanoTime() >= deadline) return busy
            delay(POLL_MILLIS)
        }
    }

    /** How long a deletion waits: a store's close is bounded by its writer's (10 s, 1.9). */
    const val WAIT_MILLIS = 10_000L
    private const val POLL_MILLIS = 10L
    private const val NANOS_PER_MILLI = 1_000_000L
}
