package cc.noharry.agent.store.file

import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.platform.FileFingerprint
import cc.noharry.agent.store.file.platform.OwnerLockHandle
import cc.noharry.agent.store.file.platform.PlatformAppendChannel
import cc.noharry.agent.store.file.platform.PlatformFileStore
import cc.noharry.agent.store.file.platform.PlatformFsCapabilities
import cc.noharry.agent.store.file.platform.PlatformReadChannel
import cc.noharry.agent.store.file.platform.StorageDiskFullException
import cc.noharry.agent.store.file.platform.StorageIoException
import cc.noharry.agent.store.file.platform.SyncOutcome
import kotlin.random.Random

internal class SimulatedCrashException(message: String) : RuntimeException(message)

internal interface FaultInterceptor {
    fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int = bytes.size
    fun beforeForce(path: String) {}
    fun afterForce(path: String) {}
    fun beforeAtomicWrite(path: String) {}
}

/**
 * Deterministic in-memory [PlatformFileStore] with 4 KiB sector-granularity power-cut/tear simulation,
 * crash-boundary injection, `ENOSPC` injection, and raw byte bit-flip helpers for Q1/Q3–Q7/Q10.
 */
internal class InMemoryFaultFileStore(
    override val capabilities: PlatformFsCapabilities = PlatformFsCapabilities(
        supportsDirSync = true,
        isCopyOnWrite = false,
        supportsFullFsync = false,
        defaultSectorAlignBarriers = true,
    ),
) : PlatformFileStore {
    private class FileEntry(
        var durable: ByteArray = ByteArray(0),
        var buffered: ByteArray = ByteArray(0),
        val dirtySectors: MutableSet<Int> = linkedSetOf(),
        var modSeq: Long = 1L,
    )

    private val files = linkedMapOf<String, FileEntry>()
    private val locks = linkedMapOf<String, InMemoryLockHandle>()
    private var modCounter: Long = 1L
    var interceptor: FaultInterceptor? = null
    var forceCount: Int = 0
        private set
    var atomicWriteCount: Int = 0
        private set

    override fun canonicalize(path: String): String = norm(path)
    override fun mkdirs(dirPath: String, syncNewParents: Boolean) {}
    override fun exists(path: String): Boolean = norm(path) in files
    override fun statFile(path: String): FileFingerprint? = files[norm(path)]?.let { FileFingerprint(it.buffered.size.toLong(), it.modSeq) }
    override fun deleteIfExists(path: String): Boolean = files.remove(norm(path)) != null
    override fun syncDirectory(dirPath: String) {}
    override fun activeLockCount(ownerId: String?): Int =
        if (ownerId == null) locks.size else locks.values.count { it.ownerId == ownerId }

    override fun quiesceForSuspension(ownerId: String?): Int {
        val targets = locks.values.filter { ownerId == null || it.ownerId == ownerId }
        targets.forEach { it.close() }
        return targets.size
    }

    override fun listNames(dirPath: String): List<String> {
        val prefix = norm(dirPath).trimEnd('/') + "/"
        val names = linkedSetOf<String>()
        for (path in files.keys) {
            if (!path.startsWith(prefix)) continue
            val rest = path.removePrefix(prefix)
            val seg = rest.substringBefore('/')
            if (seg.isNotEmpty()) names += seg
        }
        return names.sorted()
    }

    override fun atomicWriteFile(dirPath: String, fileName: String, bytes: ByteArray) {
        val target = norm("$dirPath/$fileName")
        interceptor?.beforeAtomicWrite(target)
        atomicWriteCount++
        val copy = bytes.copyOf()
        files[target] = FileEntry(durable = copy.copyOf(), buffered = copy, modSeq = ++modCounter)
    }

    override fun tryAcquireLock(lockFilePath: String, ownerId: String): OwnerLockHandle? {
        val key = norm(lockFilePath)
        if (key in locks) return null
        files.getOrPut(key) { FileEntry(modSeq = ++modCounter) }
        return InMemoryLockHandle(key, ownerId).also { locks[key] = it }
    }

    override fun readLockEpochHint(lockFilePath: String): Long? {
        val bytes = files[norm(lockFilePath)]?.buffered ?: return null
        return FlogFrameCodec.decodeLockEpoch(bytes)
    }

    override fun openAppendChannel(path: String, createIfMissing: Boolean): PlatformAppendChannel {
        val key = norm(path)
        val entry = files[key] ?: if (createIfMissing) FileEntry().also { files[key] = it }
        else throw StorageIoException("Missing file: $key")
        return InMemoryAppendChannel(key, entry)
    }

    override fun openReadChannel(path: String): PlatformReadChannel? {
        val entry = files[norm(path)] ?: return null
        return InMemoryReadChannel(entry)
    }

    fun rawBytes(path: String): ByteArray = files.getValue(norm(path)).buffered.copyOf()

    fun setRawBytes(path: String, bytes: ByteArray) {
        val key = norm(path)
        files[key] = FileEntry(durable = bytes.copyOf(), buffered = bytes.copyOf(), modSeq = ++modCounter)
    }

    fun flipBit(path: String, offset: Int, bitMask: Int = 0x01) {
        val e = files.getValue(norm(path))
        e.buffered[offset] = (e.buffered[offset].toInt() xor bitMask).toByte()
        if (offset < e.durable.size) e.durable[offset] = e.buffered[offset]
        e.modSeq = ++modCounter
    }

    fun truncateRaw(path: String, newSize: Int) {
        val e = files.getValue(norm(path))
        e.buffered = e.buffered.copyOf(newSize)
        e.durable = e.durable.copyOf(newSize)
        e.dirtySectors.clear()
        e.modSeq = ++modCounter
    }

    fun simulateCrashResetLocks() {
        locks.values.toList().forEach { it.invalidateOnCrash() }
        locks.clear()
    }

    /**
     * Simulates sudden power loss at 4 KiB physical sector granularity:
     * - Clean synced sectors remain untouched.
     * - Dirty unsynced sectors may revert, land, or tear mid-sector (corrupting any bytes sharing that 4 KiB sector!).
     */
    fun simulatePowerCut4k(path: String, seed: Int) {
        locks.values.toList().forEach { it.invalidateOnCrash() }
        locks.clear()
        val entry = files[norm(path)] ?: return
        val rng = Random(seed)
        val sectorBytes = FlogWireFormat.SECTOR_ALIGN_BYTES
        val maxLen = maxOf(entry.durable.size, entry.buffered.size)
        val out = entry.durable.copyOf(maxLen)
        var finalLen = entry.durable.size
        for (sector in entry.dirtySectors.sorted()) {
            val sStart = sector * sectorBytes
            val sEnd = minOf(maxLen, sStart + sectorBytes)
            when (rng.nextInt(3)) {
                0 -> Unit // unsynced sector lost completely (stays at durable image)
                1 -> {
                    val copyEnd = minOf(entry.buffered.size, sEnd)
                    if (copyEnd > sStart) {
                        entry.buffered.copyInto(out, sStart, sStart, copyEnd)
                        if (copyEnd > finalLen) finalLen = copyEnd
                    }
                }
                else -> {
                    // Partial sector tear corrupts bytes across the entire re-dirtied 4 KiB sector!
                    for (i in sStart until sEnd) {
                        val b = if (i < entry.buffered.size) entry.buffered[i].toInt() else 0
                        out[i] = (b xor (rng.nextInt(1, 256))).toByte()
                    }
                    if (sEnd > finalLen) finalLen = sEnd
                }
            }
        }
        val trimmed = out.copyOf(finalLen)
        entry.durable = trimmed.copyOf()
        entry.buffered = trimmed
        entry.dirtySectors.clear()
    }

    private fun markDirty(entry: FileEntry, start: Long, length: Int) {
        if (length <= 0) return
        val s0 = (start / FlogWireFormat.SECTOR_ALIGN_BYTES).toInt()
        val s1 = ((start + length - 1) / FlogWireFormat.SECTOR_ALIGN_BYTES).toInt()
        for (s in s0..s1) entry.dirtySectors += s
    }

    private inner class InMemoryLockHandle(
        override val canonicalPath: String,
        val ownerId: String,
    ) : OwnerLockHandle {
        override var isHeld: Boolean = true
            private set

        override fun readEpochHeader(): Long? {
            check(isHeld) { "Lock handle for '$canonicalPath' is closed." }
            val bytes = files[canonicalPath]?.buffered ?: return null
            return FlogFrameCodec.decodeLockEpoch(bytes)
        }

        override fun writeEpochHeader(epoch: Long) {
            check(isHeld) { "Lock handle for '$canonicalPath' is closed." }
            val encoded = FlogFrameCodec.encodeLockEpoch(epoch)
            files[canonicalPath] = FileEntry(durable = encoded.copyOf(), buffered = encoded, modSeq = ++modCounter)
        }

        fun invalidateOnCrash() {
            isHeld = false
        }

        override fun close() {
            if (!isHeld) return
            isHeld = false
            if (locks[canonicalPath] === this) locks.remove(canonicalPath)
        }
    }

    private open inner class InMemoryReadChannel(protected val entry: FileEntry) : PlatformReadChannel {
        override fun size(): Long = entry.buffered.size.toLong()

        override fun pread(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (offset < 0L || offset >= entry.buffered.size.toLong() || length <= 0) return 0
            val avail = minOf(length, entry.buffered.size - offset.toInt())
            entry.buffered.copyInto(dst, dstOffset, offset.toInt(), offset.toInt() + avail)
            return avail
        }

        override fun close() {}
    }

    private inner class InMemoryAppendChannel(
        private val path: String,
        entry: FileEntry,
    ) : InMemoryReadChannel(entry), PlatformAppendChannel {
        override fun pwriteAll(offset: Long, src: ByteArray, srcOffset: Int, length: Int) {
            val needed = (offset + length).toInt()
            if (entry.buffered.size < needed) entry.buffered = entry.buffered.copyOf(needed)
            src.copyInto(entry.buffered, offset.toInt(), srcOffset, srcOffset + length)
            entry.modSeq = ++modCounter
            markDirty(entry, offset, length)
        }

        override fun appendAll(src: ByteArray, srcOffset: Int, length: Int): Long {
            val start = entry.buffered.size.toLong()
            val slice = src.copyOfRange(srcOffset, srcOffset + length)
            val allowed = interceptor?.beforeAppend(path, start, slice) ?: length
            if (allowed < length) {
                if (allowed > 0) pwriteAll(start, slice, 0, allowed)
                throw SimulatedCrashException("Injected partial write at $path ($allowed/$length bytes).")
            }
            pwriteAll(start, slice, 0, length)
            return start
        }

        override fun force(fullSync: Boolean): SyncOutcome {
            interceptor?.beforeForce(path)
            forceCount++
            entry.durable = entry.buffered.copyOf()
            entry.dirtySectors.clear()
            interceptor?.afterForce(path)
            return if (capabilities.supportsFullFsync && fullSync) SyncOutcome.FULL_SYNC else SyncOutcome.FALLBACK_FSYNC
        }

        override fun truncate(newSize: Long) {
            entry.buffered = entry.buffered.copyOf(newSize.toInt())
            entry.modSeq = ++modCounter
            markDirty(entry, maxOf(0L, newSize - 1L), 1)
        }
    }

    private fun norm(path: String): String = path.replace('\\', '/').replace(Regex("/+"), "/").trimEnd('/').ifEmpty { "/" }

    companion object {
        fun enospcInterceptor(failOnPathContains: String, failOnAppendCall: Int = 1): FaultInterceptor = object : FaultInterceptor {
            private var seen = 0
            override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int {
                if (failOnPathContains in path && ++seen == failOnAppendCall) {
                    throw StorageDiskFullException("ENOSPC injected at $path (call #$seen).")
                }
                return bytes.size
            }
        }
    }
}
