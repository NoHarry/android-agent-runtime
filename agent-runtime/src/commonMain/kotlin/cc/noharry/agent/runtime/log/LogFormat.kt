package cc.noharry.agent.runtime.log

import cc.noharry.agent.platform.PlatformSha256

/** Current session log record format version (`LogCodec.FORMAT_VERSION`). */
internal const val LOG_FORMAT_VERSION: Int = 4

/** Lowercase hex SHA-256 of [bytes], computed without thread-local state via [PlatformSha256]. */
internal fun sha256Hex(bytes: ByteArray): String = PlatformSha256.hex(bytes)

/** True when [value] is a 64-character lowercase hexadecimal SHA-256 digest. */
internal fun isSha256Hex(value: String): Boolean {
    if (value.length != SHA256_HEX_LENGTH) return false
    for (index in 0 until SHA256_HEX_LENGTH) {
        val c = value[index]
        val valid = (c in '0'..'9') || (c in 'a'..'f')
        if (!valid) return false
    }
    return true
}

/**
 * Explicit per-call staging context holding blobs folded during a single record encode/append call.
 * Passed explicitly into encoding, string folding, and projection apply helpers instead of using a `ThreadLocal`.
 */
internal class BlobFoldContext(
    initial: Map<String, ByteArray> = emptyMap(),
) {
    private val staged = LinkedHashMap<String, ByteArray>(initial)

    val blobs: Map<String, ByteArray> get() = staged

    val isEmpty: Boolean get() = staged.isEmpty()

    fun put(sha256: String, bytes: ByteArray) {
        if (sha256 !in staged) staged[sha256] = bytes
    }

    operator fun get(sha256: String): ByteArray? = staged[sha256]

    fun copyOf(sha256: String): ByteArray? = staged[sha256]?.copyOf()

    companion object {
        val EMPTY: BlobFoldContext = BlobFoldContext()
    }
}

private const val SHA256_HEX_LENGTH = 64
