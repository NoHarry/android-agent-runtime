@file:OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.android.log.AndroidLogStorage
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/** Observes the production driver's complete purge transactions without changing its settings or batch sizes. */
internal class MeasuredAndroidFactory(
    private val delegate: LogStorageFactory = AndroidLogStorage.Factory(),
) : LogStorageFactory by delegate {
    val purges = ConcurrentLinkedQueue<PurgeTiming>()
    val committedDataBytes = AtomicLong()

    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun commit(batch: CommitBatch) {
                storage.commit(batch)
                committedDataBytes.addAndGet(batch.rows.sumOf { it.data.toByteArray(Charsets.UTF_8).size.toLong() } +
                    batch.blobs.sumOf { it.bytes.size.toLong() } + batch.snapshots.sumOf { it.state.size.toLong() } +
                    batch.indexes.sumOf { it.state.size.toLong() })
            }

            override fun purge(log: Long, maxRows: Int): Boolean {
                val started = System.nanoTime()
                var complete = false
                try { complete = storage.purge(log, maxRows); return complete } finally {
                    purges += PurgeTiming(database.canonicalPath, log, System.nanoTime() - started, complete)
                }
            }
        }
    }
}

internal data class PurgeTiming(val database: String, val log: Long, val nanos: Long, val complete: Boolean)
