package cc.noharry.agent.store.file.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmPlatformFileStoreTest {
    private val store = defaultPlatformFileStore()
    private val tempDirs = mutableListOf<Path>()

    @AfterTest
    fun tearDown() {
        store.quiesceForSuspension()
        tempDirs.forEach { dir ->
            runCatching {
                Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
        tempDirs.clear()
    }

    private fun newTempDir(prefix: String): Path =
        Files.createTempDirectory(prefix).also(tempDirs::add)

    /**
     * Q11 regression test for `StoreLockJvm.kt:12-33` POSIX `fcntl` lock-drop bug:
     * a second same-process `tryAcquireLock` (including via non-normalized / symlink path) MUST NOT open and close a
     * second FileChannel, so an external OS process MUST still see the lock as busy until handle1 is released.
     */
    @Test
    fun q11SameProcessContentionNeverDropsPosixKernelLockAgainstChildProcess() {
        val dir = newTempDir("flog-q11-")
        val lockPath = dir.resolve("owners/aa/tree-1.lock")
        val handle1 = assertNotNull(store.tryAcquireLock(lockPath.toString()))
        assertTrue(handle1.isHeld)
        assertEquals(1, store.activeLockCount())

        // Same-process re-acquisition via exact and unnormalized paths must return null without dropping kernel lock.
        assertNull(store.tryAcquireLock(lockPath.toString()))
        val unnormalized = dir.resolve("owners/aa/../aa/tree-1.lock")
        assertNull(store.tryAcquireLock(unnormalized.toString()))

        // External OS JVM process MUST still be refused while handle1 is open.
        assertEquals(EXIT_BUSY, runLockProbeChild(lockPath, writeEpoch = null))
        assertTrue(handle1.isHeld)

        // After releasing handle1, external OS process acquires lock and writes epoch header 42.
        handle1.close()
        assertFalse(handle1.isHeld)
        assertEquals(0, store.activeLockCount())
        assertEquals(EXIT_ACQUIRED, runLockProbeChild(lockPath, writeEpoch = 42L))

        val handle2 = assertNotNull(store.tryAcquireLock(lockPath.toString()))
        assertEquals(42L, handle2.readEpochHeader())
        handle2.writeEpochHeader(43L)
        handle2.close()
    }

    @Test
    fun quiesceForSuspensionReleasesAllActiveLocks() {
        val dir = newTempDir("flog-quiesce-")
        val l1 = assertNotNull(store.tryAcquireLock(dir.resolve("a.lock").toString()))
        val l2 = assertNotNull(store.tryAcquireLock(dir.resolve("b.lock").toString()))
        assertEquals(2, store.activeLockCount())
        assertEquals(2, store.quiesceForSuspension())
        assertEquals(0, store.activeLockCount())
        assertFalse(l1.isHeld)
        assertFalse(l2.isHeld)
    }

    @Test
    fun appendReadTruncateAndAtomicWriteWorkWithoutTempLeaks() {
        val dir = newTempDir("flog-io-")
        val logPath = dir.resolve("trees/00/t1.flog").toString()
        assertNull(store.openReadChannel(logPath))

        val part1 = "first-frame-bytes".encodeToByteArray()
        val part2 = "second-frame-bytes".encodeToByteArray()
        store.openAppendChannel(logPath, createIfMissing = true).use { ch ->
            assertEquals(0L, ch.appendAll(part1))
            assertEquals(part1.size.toLong(), ch.appendAll(part2))
            assertEquals(SyncOutcome.FULL_SYNC, ch.force(true))

            store.openReadChannel(logPath)!!.use { reader ->
                assertEquals((part1.size + part2.size).toLong(), reader.size())
                val buf = ByteArray(part2.size)
                assertEquals(part2.size, reader.pread(part1.size.toLong(), buf))
                assertContentEquals(part2, buf)
            }

            ch.truncate(part1.size.toLong())
            ch.force(true)
            assertEquals(part1.size.toLong(), ch.size())
        }

        val cacheDir = dir.resolve("cache").toString()
        store.atomicWriteFile(cacheDir, "catalog.bin", "v1".encodeToByteArray())
        store.atomicWriteFile(cacheDir, "catalog.bin", "v2-updated".encodeToByteArray())
        assertEquals(listOf("catalog.bin"), store.listNames(cacheDir))
        assertFailsWith<IllegalArgumentException> { store.atomicWriteFile(cacheDir, "../escape", ByteArray(1)) }
    }

    @Test
    fun classifyJvmIoMapsDiskFullErrors() {
        assertIs<StorageDiskFullException>(classifyJvmIo("w", IOException("No space left on device")))
        assertIs<StorageDiskFullException>(classifyJvmIo("w", IOException("Disk quota exceeded")))
        assertIs<StorageDiskFullException>(classifyJvmIo("w", IOException("There is not enough space on the disk")))
        assertIs<StorageIoException>(classifyJvmIo("w", IOException("Broken pipe")))
    }

    private fun runLockProbeChild(lockPath: Path, writeEpoch: Long?): Int {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val cp = System.getProperty("java.class.path")
        val cmd = buildList {
            add(javaBin)
            add("-cp")
            add(cp)
            add(LockProbeChild::class.java.name)
            add(lockPath.toString())
            if (writeEpoch != null) add(writeEpoch.toString())
        }
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "LockProbeChild timed out.")
        return proc.exitValue()
    }

    companion object {
        const val EXIT_ACQUIRED: Int = 10
        const val EXIT_BUSY: Int = 20
        const val EXIT_ERROR: Int = 30
    }
}

/** Child JVM process invoked by `JvmPlatformFileStoreTest` to verify OS-level advisory lock isolation. */
object LockProbeChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val exitCode = try {
            val handle = defaultPlatformFileStore().tryAcquireLock(args[0])
            if (handle == null) {
                JvmPlatformFileStoreTest.EXIT_BUSY
            } else {
                handle.use { h ->
                    args.getOrNull(1)?.toLongOrNull()?.let(h::writeEpochHeader)
                }
                JvmPlatformFileStoreTest.EXIT_ACQUIRED
            }
        } catch (_: Throwable) {
            JvmPlatformFileStoreTest.EXIT_ERROR
        }
        exitProcess(exitCode)
    }
}
