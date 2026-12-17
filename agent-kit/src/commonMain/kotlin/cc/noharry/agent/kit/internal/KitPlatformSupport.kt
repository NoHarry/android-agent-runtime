package cc.noharry.agent.kit.internal

import kotlin.time.Clock
import kotlin.time.TimeSource
import okio.ByteString.Companion.toByteString

/** Pure-KMP SHA-256 helper shared across MCP PKCE and VFS snapshots (zero cinterop). */
internal object KitSha256 {
    fun digest(bytes: ByteArray): ByteArray = bytes.toByteString().sha256().toByteArray()
    fun hex(bytes: ByteArray): String = bytes.toByteString().sha256().hex()
}

/** Pure-KMP wall and monotonic clock helper for Ring-2 subsystems. */
internal object KitClock {
    private val origin = TimeSource.Monotonic.markNow()
    fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()
    fun currentEpochMillis(): Long = currentTimeMillis()
    fun monotonicMillis(): Long = origin.elapsedNow().inWholeMilliseconds
    fun monotonicNanos(): Long = origin.elapsedNow().inWholeNanoseconds
}

/** Lightweight platform reentrant lock for synchronous non-suspending Ring-2 caches/tables. */
internal expect class KitReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> KitReentrantLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}
