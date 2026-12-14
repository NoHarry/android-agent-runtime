package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.Maintenance
import cc.noharry.agent.runtime.log.store.MaintenanceResult
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import cc.noharry.agent.runtime.log.store.StorageCorruptException
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.runtime.log.store.WriterLocks
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Verifies writer-shutdown lifecycle and salvage ownership safety:
 * - When `LogWriter.close()` times out while maintenance/salvage is still active, `ThreadLogs.close()` retains
 *   `writer.lock`, storage, and root-closing registration until the worker thread actually exits.
 * - `replaceAfterSalvage()` aborts cleanly when the store is closed or storage ownership changed, removing staged
 *   salvage artifacts only while `writer.lock` is held.
 * - Normal close remains synchronous, fast, leak-free, and idempotent.
 */
class WriterShutdownLifecycleTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val dirs = ArrayList<File>()

    private fun tempRoot(prefix: String): File = Files.createTempDirectory(prefix).toFile().also { dirs += it }

    @After
    fun cleanup() = dirs.forEach { it.deleteRecursively() }

    @Test
    fun closeTimeoutDuringSalvageRetainsLockAndStorageThenAbortsReplaceAndDefersTeardown() {
        val root = tempRoot("shutdown-salvage-").canonicalFile
        val factory = BlockingSalvageFactory()
        val settings = LogFixture.QUICK.copy(writerCloseMillis = 40, writerJoinMillis = 40)
        val payload = "cas-survives-aborted-salvage".toByteArray()

        val lease = ThreadLogs.forRoot(root, factory, settings)
        val store = lease.logs
        val log = store.create("t1", obj("id" to "t1"))
        val sha = log.putBlob(payload, "text/plain")
        log.append(RecordType.TOOL_RESULT, obj("blob" to sha))
        log.flushNow()
        val oldEpoch = store.storage().meta(LogSchema.META_EPOCH)!!

        factory.injectCorruptQuickCheck.set(true)
        store.reportCorrupt(StorageCorruptException("injected corruption"))
        assertTrue("salvage entered", factory.salvageEntered.await(10, TimeUnit.SECONDS))

        lease.close()
        assertTrue("store marked closed", store.closed)
        assertFalse("writer stopped accepting work", store.writer.isOpen)
        assertDeferredHoldActive(root, factory)

        // Repeated close while deferred teardown is pending must stay idempotent and safe.
        store.close()
        assertDeferredHoldActive(root, factory)

        factory.releaseSalvage.countDown()
        assertSalvageAbortCompletedCleanly(root, factory, oldEpoch, sha, payload)
    }

    private fun assertDeferredHoldActive(root: File, factory: BlockingSalvageFactory) {
        assertFalse("live storage must stay open during active salvage", factory.liveStorageClosed.get())
        assertNull("writer.lock must stay held during active salvage", WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK)))
        assertTrue("root must remain busy until deferred teardown completes", LogStoreRoots.busyUnder(root).isNotEmpty())
    }

    private fun assertSalvageAbortCompletedCleanly(
        root: File,
        factory: BlockingSalvageFactory,
        oldEpoch: String,
        sha: String,
        payload: ByteArray,
    ) {
        assertTrue("deferred teardown closed live storage", factory.liveStorageClosedLatch.await(10, TimeUnit.SECONDS))
        assertTrue("root cleared once deferred teardown finishes", eventually(5_000) { LogStoreRoots.busyUnder(root).isEmpty() })
        assertFalse("storage close never overlapped active salvage", factory.closeOverlappedSalvage.get())
        assertEquals("live storage closed exactly once", 1, factory.liveStorageCloses.get())
        assertEquals("closed store never reopened storage after salvage abort", 1, factory.liveStorageOpens.get())
        assertFalse("marker was never written", File(root, Salvage.MARKER).exists())
        assertFalse("staged salvage DB cleaned up", File(root, Salvage.SALVAGE_DATABASE).exists())
        assertFalse("staged salvage blobs cleaned up", File(root, Salvage.SALVAGE_BLOBS).exists())
        assertTrue("no corrupt-* quarantine created", root.listFiles().orEmpty().none { it.name.startsWith(Salvage.CORRUPT_PREFIX) })

        val lockAfter = WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK))
        assertNotNull("writer.lock released after deferred teardown", lockAfter)
        lockAfter!!.release()

        ThreadLogs(root, JdbcLogStorage.Factory(), settings = LogFixture.QUICK).use { reopened ->
            assertEquals(StorageMode.WRITER, reopened.mode)
            assertEquals("original live DB untouched", oldEpoch, reopened.storage().meta(LogSchema.META_EPOCH))
            assertArrayEquals(payload, reopened.open("t1")!!.readBlob(sha))
        }
    }

    @Test
    fun closeTimeoutDuringMaintenanceMakesForRootSuccessorWaitForDeferredTeardown() {
        val root = tempRoot("shutdown-maint-").canonicalFile
        val factory = BlockingPurgeFactory()
        val settings = LogFixture.QUICK.copy(writerCloseMillis = 40, writerJoinMillis = 40)

        val first = ThreadLogs.forRoot(root, factory, settings)
        first.logs.create("alpha", obj("id" to "alpha")).appendMessages(1)
        first.logs.create("to-delete", obj("id" to "to-delete")).appendMessages(1)
        assertTrue(first.logs.delete("to-delete"))
        assertTrue("purge maintenance entered", factory.purgeEntered.await(10, TimeUnit.SECONDS))

        first.close()
        assertFalse("live storage kept open while purge runs", factory.liveStorageClosed.get())
        assertNull("writer.lock kept held while purge runs", WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK)))

        val successorMode = AtomicReference<StorageMode>()
        val successorReady = CountDownLatch(1)
        val successorFailure = AtomicReference<Throwable>()
        val successor = Thread({
            try {
                ThreadLogs.forRoot(root, JdbcLogStorage.Factory(), LogFixture.QUICK).use { next ->
                    successorMode.set(next.logs.mode)
                    assertNotNull(next.logs.open("alpha"))
                }
            } catch (t: Throwable) {
                successorFailure.set(t)
            } finally {
                successorReady.countDown()
            }
        }, "test-forRoot-successor")
        successor.start()

        assertFalse("successor must wait while predecessor still owns writer.lock", successorReady.await(120, TimeUnit.MILLISECONDS))
        factory.releasePurge.countDown()
        assertTrue("successor finished after deferred teardown", successorReady.await(10, TimeUnit.SECONDS))
        assertNull("successor saw no failure: ${successorFailure.get()}", successorFailure.get())
        assertEquals("successor opened as WRITER after clean handoff", StorageMode.WRITER, successorMode.get())
        assertFalse("storage close never overlapped purge", factory.closeOverlappedPurge.get())
        assertTrue("root no longer busy", LogStoreRoots.busyUnder(root).isEmpty())
    }

    @Test
    fun replaceAfterSalvageAbortsWhenClosedOrOwnershipChangedOrLockUnheld() {
        val root = tempRoot("salvage-guard-").canonicalFile
        val factory = JdbcLogStorage.Factory()
        val stagedDb = File(root, Salvage.SALVAGE_DATABASE)
        val stagedBlobs = File(root, Salvage.SALVAGE_BLOBS)

        val closedStore = ThreadLogs(root, factory, settings = LogFixture.QUICK)
        closedStore.create("k", obj("id" to "k")).appendMessages(1)
        val epoch = closedStore.storage().meta(LogSchema.META_EPOCH)!!
        closedStore.writer.close()

        val salvage = Salvage(closedStore, root, factory)
        salvage.build(StorageCorruptException("injected"), closedStore.openedStorage())
        assertTrue(stagedDb.isFile && stagedBlobs.isDirectory)

        // Wrong expectedStorage while still holding lock -> aborts and cleans up staging.
        val otherStorage = MemoryLogStorage.Factory().open(File("memory:other.db"), readOnly = false) { CommitBatch() }
        try {
            assertFalse("changed storage ownership aborts", closedStore.replaceAfterSalvage(salvage, expectedStorage = otherStorage))
        } finally {
            otherStorage.close()
        }
        assertFalse("staging db cleaned while lock held", stagedDb.exists())
        assertFalse("staging blobs cleaned while lock held", stagedBlobs.exists())
        assertEquals("epoch unchanged after ownership abort", epoch, closedStore.storage().meta(LogSchema.META_EPOCH))

        // Rebuild staging, close store (releasing lock), then call replaceAfterSalvage -> aborts without touching files.
        salvage.build(StorageCorruptException("injected"), closedStore.openedStorage())
        closedStore.close()
        assertFalse("closed store aborts replace", closedStore.replaceAfterSalvage(salvage))
        assertNull("closed store did not reopen storage", closedStore.openedStorage())
        assertTrue("closed store without lock must not delete another owner's staging files", stagedDb.isFile)
        assertTrue("no corrupt-* quarantine created", root.listFiles().orEmpty().none { it.name.startsWith(Salvage.CORRUPT_PREFIX) })

        // Read-only store without writer.lock also aborts without modifying files.
        val heldLock = checkNotNull(WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK)))
        try {
            ThreadLogs(root, factory, settings = LogFixture.QUICK).use { reader ->
                assertEquals(StorageMode.LOCKED, reader.mode)
                assertFalse("read-only store aborts replace", reader.replaceAfterSalvage(salvage))
                assertTrue("read-only store leaves staging untouched", stagedDb.isFile)
            }
        } finally {
            heldLock.release()
        }
    }

    @Test
    fun logWriterCloseReportsStoppedStatusAndRunsDeferredCallbacksOnNormalAndErrorExit() {
        verifyDeferredStop(throwError = false)
        verifyDeferredStop(throwError = true)
    }

    @Test
    fun normalCloseRunsSynchronouslyAndRepeatedCloseIsIdempotent() {
        val root = tempRoot("normal-close-").canonicalFile
        val factory = CountingCloseFactory()
        val store = ThreadLogs(root, factory, settings = LogFixture.QUICK)
        store.create("t", obj("id" to "t")).appendMessages(2)
        val callerName = Thread.currentThread().name

        store.close()
        assertEquals("storage closed synchronously on caller thread", callerName, factory.closedOn.get())
        assertEquals("storage closed once", 1, factory.closes.get())
        val lock = WriterLocks.PROCESS.tryAcquire(File(root, ThreadLogs.WRITER_LOCK))
        assertNotNull("writer.lock released synchronously", lock)
        lock!!.release()

        store.close()
        assertEquals("repeated close is idempotent", 1, factory.closes.get())
    }

    private fun verifyDeferredStop(throwError: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val offered = AtomicBoolean(false)
        val host = object : WriterHost {
            override fun commit(batch: CommitBatch) {}
            override fun transaction(block: ((CommitBatch) -> Unit) -> Unit) {}
            override fun idleDueInNanos(): Long = Long.MAX_VALUE
            override fun afterBatch(waited: Boolean) {}
            override fun commitFailed(failure: Throwable) {}
            override fun idleWork(): (() -> Boolean)? = if (offered.compareAndSet(false, true)) {
                {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    if (throwError) throw AssertionError("injected writer error")
                    false
                }
            } else null
        }
        val writer = LogWriter(host, lingerMillis = 2, closeMillis = 30, joinMillis = 30)
        writer.poke()
        assertTrue("idle work started", entered.await(10, TimeUnit.SECONDS))
        assertFalse("close times out while idle work blocks", writer.close())

        val deferredCount = AtomicInteger()
        val deferredDone = CountDownLatch(1)
        assertFalse("callback deferred while worker alive", writer.runWhenStopped {
            deferredCount.incrementAndGet()
            deferredDone.countDown()
        })
        assertEquals("callback has not run yet", 0, deferredCount.get())

        release.countDown()
        assertTrue("deferred callback ran on worker exit", deferredDone.await(10, TimeUnit.SECONDS))
        assertEquals("deferred callback ran once", 1, deferredCount.get())
        assertTrue("subsequent close observes stopped writer", writer.close())
        val immediateCount = AtomicInteger()
        assertTrue("runWhenStopped runs immediately once stopped", writer.runWhenStopped { immediateCount.incrementAndGet() })
        assertEquals(1, immediateCount.get())
    }

    private class BlockingSalvageFactory : LogStorageFactory {
        private val delegate = JdbcLogStorage.Factory()
        override val name: String get() = delegate.name

        val injectCorruptQuickCheck = AtomicBoolean(false)
        val salvageEntered = CountDownLatch(1)
        val releaseSalvage = CountDownLatch(1)
        val liveStorageClosed = AtomicBoolean(false)
        val liveStorageClosedLatch = CountDownLatch(1)
        val liveStorageOpens = AtomicInteger()
        val liveStorageCloses = AtomicInteger()
        val salvageActive = AtomicBoolean(false)
        val closeOverlappedSalvage = AtomicBoolean(false)

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            if (database.name == Salvage.SALVAGE_DATABASE) return wrapSalvage(storage)
            liveStorageOpens.incrementAndGet()
            return wrapLive(storage)
        }

        private fun wrapLive(storage: LogStorage): LogStorage = object : LogStorage by storage {
            override fun maintain(task: Maintenance): MaintenanceResult {
                if (task is Maintenance.QuickCheck && injectCorruptQuickCheck.get()) {
                    return MaintenanceResult(problems = listOf("injected page corruption"))
                }
                return storage.maintain(task)
            }

            override fun close() {
                if (salvageActive.get()) closeOverlappedSalvage.set(true)
                liveStorageCloses.incrementAndGet()
                liveStorageClosed.set(true)
                try {
                    storage.close()
                } finally {
                    liveStorageClosedLatch.countDown()
                }
            }
        }

        private fun wrapSalvage(storage: LogStorage): LogStorage {
            salvageActive.set(true)
            val blocked = AtomicBoolean(false)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    if (blocked.compareAndSet(false, true)) {
                        salvageEntered.countDown()
                        releaseSalvage.await(10, TimeUnit.SECONDS)
                        if (liveStorageClosed.get()) closeOverlappedSalvage.set(true)
                    }
                    storage.commit(batch)
                }

                override fun close() {
                    try {
                        storage.close()
                    } finally {
                        salvageActive.set(false)
                    }
                }
            }
        }

        override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
    }

    private class BlockingPurgeFactory : LogStorageFactory {
        private val delegate = JdbcLogStorage.Factory()
        override val name: String get() = delegate.name

        val purgeEntered = CountDownLatch(1)
        val releasePurge = CountDownLatch(1)
        val purgeActive = AtomicBoolean(false)
        val liveStorageClosed = AtomicBoolean(false)
        val closeOverlappedPurge = AtomicBoolean(false)
        private val blocked = AtomicBoolean(false)

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun purge(log: Long, maxRows: Int): Boolean {
                    if (blocked.compareAndSet(false, true)) {
                        purgeActive.set(true)
                        purgeEntered.countDown()
                        try {
                            releasePurge.await(10, TimeUnit.SECONDS)
                            if (liveStorageClosed.get()) closeOverlappedPurge.set(true)
                            return storage.purge(log, maxRows)
                        } finally {
                            purgeActive.set(false)
                        }
                    }
                    return storage.purge(log, maxRows)
                }

                override fun close() {
                    if (purgeActive.get()) closeOverlappedPurge.set(true)
                    liveStorageClosed.set(true)
                    storage.close()
                }
            }
        }

        override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
    }

    private class CountingCloseFactory : LogStorageFactory {
        private val delegate = JdbcLogStorage.Factory()
        override val name: String get() = delegate.name

        val closes = AtomicInteger()
        val closedOn = AtomicReference<String>()

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = delegate.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun close() {
                    closedOn.set(Thread.currentThread().name)
                    closes.incrementAndGet()
                    storage.close()
                }
            }
        }

        override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
    }
}
