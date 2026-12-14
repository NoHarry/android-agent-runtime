package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CasBlobStore
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-driver Format 4 CAS tests (run on both memory and SQLite/JDBC): per-thread isolation, deduplication,
 * GC lifecycle, generation monotonicity, and corruption detection.
 */
internal abstract class CasBlobStoreTest {
    abstract val driver: StoreDriver

    private val fixtures = ArrayList<LogFixture>()

    protected fun fixture(settings: LogSettings = LogFixture.QUICK): LogFixture =
        LogFixture(driver, settings).also { fixtures += it }

    @After
    fun closeFixtures() = fixtures.forEach { runCatching { it.close() } }

    @Test
    fun perThreadBlobIsolationPreventsCrossThreadReadsBySha() {
        val fixture = fixture()
        val threadA = fixture.create("thread-a")
        val threadB = fixture.create("thread-b")
        val payload = "secret-thread-a-blob-content".toByteArray()
        val sha = threadA.putBlob(payload, "text/plain")
        threadA.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        threadA.flushNow()
        threadB.appendMessages(1)

        assertArrayEquals(payload, threadA.readBlob(sha))
        assertNull("Thread B must not read Thread A's blob by SHA", threadB.readBlob(sha))
        val storage = fixture.logs.storage()
        assertArrayEquals(payload, storage.blob(threadA.logId, sha))
        assertNull("Storage.blob must check blob_refs first", storage.blob(threadB.logId, sha))

        val reopened = fixture.reopen()
        assertArrayEquals(payload, reopened.open("thread-a")!!.readBlob(sha))
        assertNull(reopened.open("thread-b")!!.readBlob(sha))
    }

    @Test
    fun deduplicationKeepsPhysicalBlobUntilLastReferencingThreadIsPurgedAndGcRuns() {
        val fixture = fixture()
        val a = fixture.create("dedup-a")
        val b = fixture.create("dedup-b")
        val payload = ByteArray(16_384) { (it * 31).toByte() }
        val shaA = a.putBlob(payload, "application/octet-stream")
        val shaB = b.putBlob(payload, "application/octet-stream")
        assertEquals(shaA, shaB)
        a.append(RecordType.TOOL_RESULT, obj("blob" to shaA)); a.flushNow()
        b.append(RecordType.TOOL_RESULT, obj("blob" to shaB)); b.flushNow()

        val casFile = CasBlobStore.blobFile(File(fixture.root, LogSchema.BLOBS_DIR), shaA)
        if (driver.onDisk) assertTrue("CAS file exists at sharded path", casFile.isFile)

        assertTrue(fixture.logs.delete("dedup-a"))
        assertTrue(eventually { fixture.logs.storage().logs().none { it.log == a.logId } })
        assertEquals(0L, fixture.logs.storage().maintain(Maintenance.GcBlobs(sweepOrphans = true)).pages)
        if (driver.onDisk) assertTrue("CAS file remains while thread B holds ref", casFile.isFile)
        assertArrayEquals(payload, b.readBlob(shaB))

        assertTrue(fixture.logs.delete("dedup-b"))
        assertTrue(eventually { fixture.logs.storage().logs().none { it.log == b.logId } })
        assertEquals(0L, fixture.logs.storage().maintain(Maintenance.GcBlobs(sweepOrphans = true)).pages)
        if (driver.onDisk) assertFalse("CAS file unlinked after last ref purged and GC'd", casFile.isFile)
        assertNull(fixture.logs.storage().blob(b.logId, shaB))
    }

    @Test
    fun corruptedReferencedBlobThrowsStorageCorruptException() {
        val fixture = fixture()
        val log = fixture.create("corrupt-blob")
        val payload = "verify-integrity-bytes".toByteArray()
        val sha = log.putBlob(payload, "text/plain")
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()
        fixture.logs.close()

        fixture.raw().use { it.damageBlob(sha) }

        val reopened = fixture.reopen()
        val logId = reopened.open("corrupt-blob")!!.logId
        assertThrows(StorageCorruptException::class.java) {
            reopened.storage().blob(logId, sha)
        }
    }

    @Test
    fun deletedReferencedCasFileThrowsStorageCorruptException() {
        if (!driver.onDisk) return
        val fixture = fixture()
        val log = fixture.create("missing-cas")
        val payload = "must-not-disappear".toByteArray()
        val sha = log.putBlob(payload, "text/plain")
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()
        val logId = log.logId
        fixture.logs.close()

        val casFile = CasBlobStore.blobFile(File(fixture.root, LogSchema.BLOBS_DIR), sha)
        assertTrue(casFile.delete())

        val reopened = fixture.reopen()
        assertThrows(StorageCorruptException::class.java) {
            reopened.storage().blob(logId, sha)
        }
    }

    @Test
    fun generationIncreasesMonotonicallyAcrossDeleteGcAndReput() {
        val fixture = fixture()
        val payload = "reused-content-generation-check".toByteArray()
        val first = fixture.create("gen-1")
        val sha = first.putBlob(payload, "text/plain")
        first.append(RecordType.TOOL_RESULT, obj("blob" to sha)); first.flushNow()
        val gen1 = fixture.logs.storage().meta(LogSchema.META_BLOB_GENERATION)?.toLong()
        assertNotNull(gen1)

        assertTrue(fixture.logs.delete("gen-1"))
        assertTrue(eventually { fixture.logs.storage().logs().none { it.log == first.logId } })
        assertEquals(0L, fixture.logs.storage().maintain(Maintenance.GcBlobs(sweepOrphans = true)).pages)

        val second = fixture.create("gen-2")
        assertEquals(sha, second.putBlob(payload, "text/plain"))
        second.append(RecordType.TOOL_RESULT, obj("blob" to sha)); second.flushNow()
        val gen2 = fixture.logs.storage().meta(LogSchema.META_BLOB_GENERATION)?.toLong()
        assertNotNull(gen2)
        assertTrue("Expected strictly increasing generation: $gen2 > $gen1", gen2!! > gen1!!)
        assertArrayEquals(payload, second.readBlob(sha))
    }
}
