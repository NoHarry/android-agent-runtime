package cc.noharry.agent.store.file.platform

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.StoreLimits
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogHashing
import cc.noharry.agent.store.file.codec.FlogWireFormat
import kotlinx.coroutines.CoroutineDispatcher

/** Configuration for `:agent-store-file` `.flog` storage instances. */
@ExperimentalAgentRuntimeApi
data class FlogConfig(
    val defaultDurability: DurabilityMode = DurabilityMode.BARRIER_SYNC,
    val sectorAlignBarriers: Boolean? = null,
    val tailSummaryInterval: Int = FlogWireFormat.TAIL_SUMMARY_INTERVAL,
    val enableCatalogCache: Boolean = true,
    val maxObjectBytes: Long = StoreLimits.MAX_OBJECT_BYTES,
    val chunkSliceBytes: Int = StoreLimits.DEFAULT_CHUNK_BYTES,
) {
    init {
        require(tailSummaryInterval > 0) { "tailSummaryInterval must be positive." }
        require(maxObjectBytes in 1L..StoreLimits.MAX_OBJECT_BYTES) { "maxObjectBytes out of bounds." }
        require(chunkSliceBytes in 1..StoreLimits.DEFAULT_CHUNK_BYTES) { "chunkSliceBytes out of bounds." }
    }
}

/** Filesystem durability capabilities exposed by the host OS adapter. */
@InternalAgentRuntimeApi
data class PlatformFsCapabilities(
    val supportsDirSync: Boolean,
    val isCopyOnWrite: Boolean,
    val supportsFullFsync: Boolean,
    val defaultSectorAlignBarriers: Boolean,
)

/** Outcome of a durable `force()` flush (tracks explicit Apple `F_FULLFSYNC` fallback). */
@InternalAgentRuntimeApi
enum class SyncOutcome { FULL_SYNC, FALLBACK_FSYNC }

@InternalAgentRuntimeApi
class StorageDiskFullException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

@InternalAgentRuntimeApi
class StorageProtectedUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

@InternalAgentRuntimeApi
class StorageIoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Codec helper for the 16-byte persisted epoch record stored inside permanent `.lock` files. */
internal object LockEpochHeader {
    const val SIZE_BYTES: Int = FlogWireFormat.LOCK_EPOCH_BYTES
    fun encode(epoch: Long): ByteArray = FlogFrameCodec.encodeLockEpoch(epoch)
    fun decode(bytes: ByteArray): Long? = FlogFrameCodec.decodeLockEpoch(bytes)
}

/** Exclusive non-blocking OS advisory lock handle registered in the process-wide canonical registry. */
@InternalAgentRuntimeApi
interface OwnerLockHandle : AutoCloseable {
    val canonicalPath: String
    val isHeld: Boolean
    fun readEpochHeader(): Long?
    fun writeEpochHeader(epoch: Long)
}

/** Read-only positional channel for lock-free concurrent readers. */
@InternalAgentRuntimeApi
interface PlatformReadChannel : AutoCloseable {
    fun size(): Long
    fun pread(offset: Long, dst: ByteArray, dstOffset: Int = 0, length: Int = dst.size - dstOffset): Int
}

/** Exclusive-owner positional read/append/sync/truncate channel for `.flog` files. */
@InternalAgentRuntimeApi
interface PlatformAppendChannel : PlatformReadChannel {
    fun pwriteAll(offset: Long, src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset)
    fun appendAll(src: ByteArray, srcOffset: Int = 0, length: Int = src.size - srcOffset): Long
    fun force(fullSync: Boolean = true): SyncOutcome
    fun truncate(newSize: Long)
}

/** Lightweight file fingerprint `(sizeBytes, lastModifiedEpochMillis)` for authoritative catalog reconciliation. */
@InternalAgentRuntimeApi
data class FileFingerprint(
    val sizeBytes: Long,
    val lastModifiedEpochMillis: Long,
)

/** Injectable OS durability & locking contract implemented per platform and mocked for fault injection. */
@InternalAgentRuntimeApi
interface PlatformFileStore {
    val capabilities: PlatformFsCapabilities
    fun canonicalize(path: String): String
    fun mkdirs(dirPath: String, syncNewParents: Boolean = true)
    fun exists(path: String): Boolean
    fun statFile(path: String): FileFingerprint?
    fun listNames(dirPath: String): List<String>
    fun deleteIfExists(path: String): Boolean
    fun atomicWriteFile(dirPath: String, fileName: String, bytes: ByteArray)
    fun syncDirectory(dirPath: String)
    fun tryAcquireLock(lockFilePath: String, ownerId: String = DEFAULT_LOCK_OWNER): OwnerLockHandle?
    fun readLockEpochHint(lockFilePath: String): Long?
    fun openAppendChannel(path: String, createIfMissing: Boolean): PlatformAppendChannel
    fun openReadChannel(path: String): PlatformReadChannel?
    fun activeLockCount(ownerId: String? = null): Int
    fun quiesceForSuspension(ownerId: String? = null): Int

    companion object {
        const val DEFAULT_LOCK_OWNER: String = "__default__"
    }
}

/** Deterministic profile layout router enforcing `<profile>/{owners,trees,host,cache}`. */
internal object FlogPaths {
    private val VALID_TREE_ID = Regex("^[a-z0-9][a-z0-9._-]{0,127}$")

    fun validateTreeId(treeId: TreeId) {
        if (treeId == TreeId.HOST) return
        require(VALID_TREE_ID.matches(treeId.value) && ".." !in treeId.value) {
            "TreeId '${treeId.value}' must match ${VALID_TREE_ID.pattern} without '..' (or TreeId.HOST)."
        }
    }

    fun ownersDir(profileRoot: String): String = join(profileRoot, "owners")
    fun namespaceLockPath(profileRoot: String): String = join(ownersDir(profileRoot), "namespace.lock")
    fun treesDir(profileRoot: String): String = join(profileRoot, "trees")
    fun hostDir(profileRoot: String): String = join(profileRoot, "host")
    fun cacheDir(profileRoot: String): String = join(profileRoot, "cache")
    fun snapshotsDir(profileRoot: String): String = join(cacheDir(profileRoot), "snapshots")
    fun catalogPath(profileRoot: String): String = join(cacheDir(profileRoot), "catalog.bin")

    fun lockPath(profileRoot: String, treeId: TreeId): String {
        validateTreeId(treeId)
        if (treeId == TreeId.HOST) return join(hostDir(profileRoot), "owner.lock")
        return join(join(ownersDir(profileRoot), FlogHashing.shardBucketHex(treeId)), "${treeId.value}.lock")
    }

    fun flogPath(profileRoot: String, treeId: TreeId): String {
        validateTreeId(treeId)
        if (treeId == TreeId.HOST) return join(hostDir(profileRoot), "events.flog")
        return join(join(treesDir(profileRoot), FlogHashing.shardBucketHex(treeId)), "${treeId.value}.flog")
    }

    fun snapshotPath(profileRoot: String, treeId: TreeId): String {
        validateTreeId(treeId)
        val stem = if (treeId == TreeId.HOST) "host" else treeId.value
        return join(join(snapshotsDir(profileRoot), FlogHashing.shardBucketHex(treeId)), "$stem.snap")
    }

    fun join(parent: String, child: String): String {
        val clean = parent.trimEnd('/', '\\')
        return if (clean.isEmpty()) "/$child" else "$clean/$child"
    }

    fun parentOf(path: String): String? {
        val idx = path.replace('\\', '/').trimEnd('/').lastIndexOf('/')
        return when { idx < 0 -> null; idx == 0 -> "/"; else -> path.replace('\\', '/').trimEnd('/').substring(0, idx) }
    }
}

@InternalAgentRuntimeApi
expect fun defaultPlatformFileStore(): PlatformFileStore

@InternalAgentRuntimeApi
expect val defaultFileIoDispatcher: CoroutineDispatcher
