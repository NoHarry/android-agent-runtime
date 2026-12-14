package cc.noharry.agent.platform

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest

class PlatformPrimitivesTest {
    @Test
    fun platformSha256MatchesNistGoldenVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            PlatformSha256.hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PlatformSha256.hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            PlatformSha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        assertEquals(
            "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1",
            PlatformSha256.hex(
                "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu"
                    .encodeToByteArray(),
            ),
        )
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            PlatformSha256.hex(ByteArray(1_000_000) { 'a'.code.toByte() }),
        )
        val raw = PlatformSha256.digest("abc".encodeToByteArray())
        assertEquals(32, raw.size)
        assertEquals(0xba.toByte(), raw[0])
        assertEquals(0xad.toByte(), raw[31])
    }

    @Test
    fun platformClockProvidesEpochAndMonotonicTime() {
        val epoch = PlatformClock.currentTimeMillis()
        val mark = PlatformClock.markNow()
        val t1 = PlatformClock.monotonicNanos()
        val m1 = PlatformClock.monotonicMillis()
        val t2 = PlatformClock.monotonicNanos()
        val elapsed = PlatformClock.elapsedSince(mark)

        assertTrue(epoch > 1_700_000_000_000L, "epoch=$epoch")
        assertTrue(t1 >= 0L)
        assertTrue(m1 >= 0L)
        assertTrue(t2 >= t1)
        assertFalse(elapsed.isNegative())
    }

    @Test
    fun platformReentrantLockSupportsReentrancyAndReleasesOnFailure() {
        val lock = PlatformReentrantLock()
        val depthResult = lock.withLock {
            lock.withLock {
                lock.withLock { 42 }
            }
        }
        assertEquals(42, depthResult)

        assertFailsWith<IllegalStateException> {
            lock.withLock {
                lock.withLock { throw IllegalStateException("boom") }
            }
        }
        assertEquals("recovered", lock.withLock { "recovered" })
    }

    @Test
    fun durableFileOpsAtomicWriteReadListAndDelete() {
        val dir = uniqueTempDir("durable-ops")
        val targetPath = "$dir/state.bin"
        val emptyPath = "$dir/empty.bin"
        val payload1 = ByteArray(256) { it.toByte() }
        val payload2 = "updated-content".encodeToByteArray()
        try {
            assertFalse(DurableFileOps.exists(targetPath))
            assertNull(DurableFileOps.readBytesOrNull(targetPath))

            DurableFileOps.writeAtomically(dir, "state.bin", payload1)
            assertTrue(DurableFileOps.exists(targetPath))
            assertContentEquals(payload1, DurableFileOps.readBytesOrNull(targetPath))
            assertEquals(listOf("state.bin"), DurableFileOps.listFileNames(dir))

            DurableFileOps.writeAtomically(dir, "state.bin", payload2)
            DurableFileOps.writeAtomically(dir, "empty.bin", ByteArray(0))
            assertContentEquals(payload2, DurableFileOps.readBytesOrNull(targetPath))
            assertContentEquals(ByteArray(0), DurableFileOps.readBytesOrNull(emptyPath))
            assertEquals(listOf("empty.bin", "state.bin"), DurableFileOps.listFileNames(dir))
            assertNull(DurableFileOps.readBytesOrNull(dir))

            assertTrue(DurableFileOps.deleteIfExists(targetPath))
            assertFalse(DurableFileOps.deleteIfExists(targetPath))
            assertFalse(DurableFileOps.exists(targetPath))
            DurableFileOps.syncDirectory(dir)

            assertFailsWith<IllegalArgumentException> { DurableFileOps.writeAtomically(dir, "../escape", payload2) }
            assertFailsWith<IllegalArgumentException> { DurableFileOps.writeAtomically(dir, "nested/file", payload2) }
        } finally {
            DurableFileOps.deleteIfExists(targetPath)
            DurableFileOps.deleteIfExists(emptyPath)
            DurableFileOps.deleteIfExists(dir)
        }
    }

    @Test
    fun platformStoreLocksEnforceExclusionAndReleaseCleanly() {
        val dir = uniqueTempDir("store-lock")
        val lockPath = "$dir/store.lock"
        try {
            val first = assertNotNull(PlatformStoreLocks.tryAcquire(lockPath))
            assertNull(PlatformStoreLocks.tryAcquire(lockPath))

            first.close()
            first.close()

            val second = assertNotNull(PlatformStoreLocks.tryAcquire(lockPath))
            assertNull(PlatformStoreLocks.tryAcquire(lockPath))
            first.close()
            assertNull(PlatformStoreLocks.tryAcquire(lockPath))
            second.close()

            val third = assertNotNull(PlatformStoreLocks.tryAcquire(lockPath))
            third.close()
        } finally {
            DurableFileOps.deleteIfExists(lockPath)
            DurableFileOps.deleteIfExists(dir)
        }
    }

    @Test
    fun writerExecutionRunsFifoIdentifiesThreadAndDrainsOnClose() = runTest {
        val writerA = createSingleThreadWriterExecution("test-writer-a")
        val writerB = createSingleThreadWriterExecution("test-writer-b")
        try {
            assertFalse(writerA.isWriterThread())
            val observedOrder = mutableListOf<Int>()
            val onA = CompletableDeferred<Boolean>()
            val otherWriterFlag = CompletableDeferred<Boolean>()
            val afterFailure = CompletableDeferred<Boolean>()

            writerA.submit {
                observedOrder += 1
                onA.complete(writerA.isWriterThread())
                otherWriterFlag.complete(writerB.isWriterThread())
            }
            writerA.submit {
                observedOrder += 2
                throw IllegalStateException("isolated task failure")
            }
            writerA.submit {
                observedOrder += 3
                afterFailure.complete(writerA.isWriterThread())
            }

            assertTrue(onA.await())
            assertFalse(otherWriterFlag.await())
            assertTrue(afterFailure.await())
            writerA.close()
            assertEquals(listOf(1, 2, 3), observedOrder)
            assertFailsWith<IllegalStateException> { writerA.submit {} }
        } finally {
            writerA.close()
            writerB.close()
        }
    }

    private fun uniqueTempDir(prefix: String): String {
        val root = platformTempDirectoryPath().trimEnd('/')
        val dir = "$root/agent-runtime-$prefix-${PlatformClock.currentTimeMillis()}-${PlatformClock.monotonicNanos()}"
        DurableFileOps.mkdirs(dir)
        return dir
    }
}
