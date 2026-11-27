package cc.noharry.agent.runtime.log

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K1: a `FULL` commit the writer counts as a sync really syncs. One with no record rows writes the `wal_sync` token,
 * so it writes a WAL frame even when its other writes leave every page as it was (a meta row rewritten as it was) or
 * when it has nothing else to write (an idle log's snapshot in a store without projections). A `NORMAL` record 0 then
 * counts durable only after a commit that wrote a frame (the review's u1a9 c4 and c5).
 */
class ZeroFrameSyncTest {
    @Test
    fun aMetaRowRewrittenAsItWasIsStillARealSync() = withStore { logs, storage ->
        logs.setMeta("k", "v")
        val t = logs.create("T", obj("id" to "T"), syncFull = false)
        val synced = storage.commits.size
        logs.setMeta("k", "v")
        val rewrite = storage.commits.drop(synced).single()
        assertTrue("the rewrite is a FULL commit that writes a frame: $rewrite", rewrite.full && rewrite.frames > 0)
        assertClaimsOnlySyncs(storage, t)
    }

    @Test
    fun anIdleLogsSnapshotWithNothingToWriteIsStillARealSync() = withStore { logs, storage ->
        val w = logs.create("W", obj("id" to "W"))
        w.flushBlocking(0)
        val t = logs.create("T", obj("id" to "T"), syncFull = false)
        val synced = storage.commits.size
        assertTrue("evicted", t.evictIfIdle(System.nanoTime() + java.util.concurrent.TimeUnit.HOURS.toNanos(1), 0))
        val eviction = storage.commits.drop(synced)
        assertTrue("every FULL commit of the eviction writes a frame: $eviction", eviction.filter { it.full }.all { it.frames > 0 })
        val again = logs.open("T")!!
        assertClaimsOnlySyncs(storage, again)
    }

    /** The review's j1b: after a deletion whose mark failed, a rewrite as it was does not make the rebuilt log durable unsynced. */
    @Test
    fun aRewriteAsItWasAfterAFailedDeleteClaimsNoSync() = withStore { logs, storage ->
        logs.setMeta("k", "v")
        logs.create("T", obj("id" to "T"), syncFull = false)
        storage.fail = { batch -> batch.deletions.isNotEmpty() }
        assertTrue(runCatching { logs.delete("T") }.isFailure)
        storage.fail = null
        val back = logs.open("T")!!
        assertEquals(-1L, back.durableSeq)
        logs.setMeta("k", "v")
        assertClaimsOnlySyncs(storage, back)
    }

    /** [log] counts durable only what a frame-writing `FULL` commit after its record 0 synced. */
    private fun assertClaimsOnlySyncs(storage: RecordingStorage, log: ThreadLog) {
        val recordZero = storage.commits.indexOfFirst { commit -> commit.rows.contains(log.logId to 0L) }
        val syncs = storage.commits.drop(recordZero + 1).filter { it.full && it.frames > 0 }
        assertTrue("durableSeq ${log.durableSeq} needs a frame-writing FULL commit since record 0: ${storage.commits}", log.durableSeq < 0 || syncs.isNotEmpty())
        assertTrue("no FULL commit without a frame: ${storage.commits}", storage.commits.filter { it.full }.all { it.frames > 0 })
    }

    private fun withStore(block: (ThreadLogs, RecordingStorage) -> Unit) {
        val root = Files.createTempDirectory("k1-").toFile()
        val storage = RecordingStorage()
        try {
            ThreadLogs(root, storage).use { block(it, storage) }
        } finally {
            root.deleteRecursively()
        }
    }
}
