package cc.noharry.agent.store.file.codec

import cc.noharry.agent.store.TreeId
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.HashingSink
import okio.blackholeSink

/**
 * Pure-Kotlin slicing-by-4 Castagnoli CRC-32C (RFC 3720, reflected poly 0x82F63B78).
 *
 * Avoids `java.util.zip.CRC32C` (Android API 34+) so JVM, Android API 26+, and iOS execute identical code.
 */
internal object Crc32c {
    const val INITIAL: Int = -1
    private const val POLY: Int = 0x82F63B78.toInt()

    private val t0 = IntArray(256)
    private val t1 = IntArray(256)
    private val t2 = IntArray(256)
    private val t3 = IntArray(256)

    init {
        for (i in 0 until 256) {
            var crc = i
            repeat(8) { crc = if ((crc and 1) != 0) (crc ushr 1) xor POLY else crc ushr 1 }
            t0[i] = crc
        }
        for (i in 0 until 256) {
            t1[i] = (t0[i] ushr 8) xor t0[t0[i] and 0xFF]
            t2[i] = (t1[i] ushr 8) xor t0[t1[i] and 0xFF]
            t3[i] = (t2[i] ushr 8) xor t0[t2[i] and 0xFF]
        }
    }

    fun compute(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int =
        finalize(update(INITIAL, bytes, offset, length))

    fun update(seed: Int, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "Range [$offset, ${offset + length}) out of bounds for size ${bytes.size}."
        }
        var crc = seed
        var i = offset
        val end = offset + length
        while (i + 4 <= end) {
            val b0 = (bytes[i].toInt() and 0xFF) xor (crc and 0xFF)
            val b1 = (bytes[i + 1].toInt() and 0xFF) xor ((crc ushr 8) and 0xFF)
            val b2 = (bytes[i + 2].toInt() and 0xFF) xor ((crc ushr 16) and 0xFF)
            val b3 = (bytes[i + 3].toInt() and 0xFF) xor ((crc ushr 24) and 0xFF)
            crc = t3[b0] xor t2[b1] xor t1[b2] xor t0[b3]
            i += 4
        }
        while (i < end) {
            crc = (crc ushr 8) xor t0[(crc xor bytes[i].toInt()) and 0xFF]
            i++
        }
        return crc
    }

    fun finalize(crc: Int): Int = crc xor -1

    /** Binds PUB! marker to revision + preceding frame header and payload checksums (20-byte virtual input). */
    fun boundPubChecksum(revision: Long, headerChecksum: Int, payloadChecksum: Int): Int {
        val buf = ByteArray(20)
        putIntBe(buf, 0, FlogWireFormat.MAGIC_PUB)
        putLongBe(buf, 4, revision)
        putIntBe(buf, 12, headerChecksum)
        putIntBe(buf, 16, payloadChecksum)
        return compute(buf)
    }

    /** Checksum over 12-byte lock epoch header (`MAGIC_LOCK_EPOCH || epoch`). */
    fun lockEpochChecksum(epoch: Long): Int {
        val buf = ByteArray(12)
        putIntBe(buf, 0, FlogWireFormat.MAGIC_LOCK_EPOCH)
        putLongBe(buf, 4, epoch)
        return compute(buf)
    }
}

/** Streaming FIPS 180-4 SHA-256 backed by Okio `HashingSink` (zero full-object buffer allocation). */
internal class StreamingSha256 {
    private val sink = HashingSink.sha256(blackholeSink())
    private val scratch = Buffer()

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length <= 0) return
        scratch.write(bytes, offset, length)
        sink.write(scratch, length.toLong())
    }

    fun digestBytes(): ByteArray = sink.hash.toByteArray()

    fun digestHex(): String = sink.hash.hex()
}

/** Shared SHA-256 and tree-sharding helpers using in-memory Okio `ByteString`. */
internal object FlogHashing {
    private const val HEX = "0123456789abcdef"

    fun sha256Bytes(bytes: ByteArray): ByteArray = bytes.toByteString().sha256().toByteArray()

    fun sha256Hex(bytes: ByteArray): String = bytes.toByteString().sha256().hex()

    fun treeIdHash16(treeId: TreeId): ByteArray = sha256Bytes(treeId.value.encodeToByteArray()).copyOf(16)

    fun shardBucketHex(treeId: TreeId): String {
        val b = sha256Bytes(treeId.value.encodeToByteArray())[0].toInt() and 0xFF
        return charArrayOf(HEX[b ushr 4], HEX[b and 0x0F]).concatToString()
    }

    fun hexToBytes32(hex: String): ByteArray {
        require(hex.length == 64) { "Expected 64-char SHA-256 hex, got length ${hex.length}." }
        return ByteArray(32) { idx ->
            val hi = hexDigit(hex[idx * 2])
            val lo = hexDigit(hex[idx * 2 + 1])
            ((hi shl 4) or lo).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return out.concatToString()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> throw FlogCodecException("Invalid lowercase hex char '$c'.")
    }
}
