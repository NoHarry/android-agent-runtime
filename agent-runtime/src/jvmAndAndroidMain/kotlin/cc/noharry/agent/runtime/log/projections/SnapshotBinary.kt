package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.runtime.log.records.RecordFormatException
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Compact, deterministic binary writer for internal projection snapshots (`HistoryProjection`, `ItemsProjection`). */
internal class SnapshotBinaryWriter(initialCapacity: Int = 4096) {
    private val buffer = ByteArrayOutputStream(initialCapacity)
    private val out = DataOutputStream(buffer)

    val size: Int get() = out.size()

    fun putInt(value: Int) = out.writeInt(value)
    fun putLong(value: Long) = out.writeLong(value)
    fun putByte(value: Int) = out.writeByte(value)
    fun putBoolean(value: Boolean) = out.writeBoolean(value)
    fun putNullableLong(value: Long?) { out.writeByte(if (value == null) 0 else 1); if (value != null) out.writeLong(value) }
    fun putString(value: String) { val b = value.toByteArray(Charsets.UTF_8); out.writeInt(b.size); out.write(b) }
    fun putNullableString(value: String?) { if (value == null) out.writeInt(-1) else putString(value) }
    fun putRaw(bytes: ByteArray) { out.writeInt(bytes.size); out.write(bytes) }
    fun putBytes(bytes: ByteArray) = out.write(bytes)
    fun toByteArray(): ByteArray { out.flush(); return buffer.toByteArray() }
}

/** Bounded binary reader paired with [SnapshotBinaryWriter]; malformed data throws [RecordFormatException]. */
internal class SnapshotBinaryReader(private val data: ByteArray) {
    private var pos = 0

    val remaining: Int get() = data.size - pos
    fun expectMagic(expected: Int) { val m = takeInt(); if (m != expected) throw RecordFormatException("bad magic: 0x${m.toString(16)}") }
    fun expectEnd() { if (pos != data.size) throw RecordFormatException("trailing $remaining bytes in snapshot") }
    fun takeByte(): Int { need(1); return data[pos++].toInt() and 0xff }
    fun takeBoolean(): Boolean = when (val b = takeByte()) { 0 -> false; 1 -> true; else -> throw RecordFormatException("bad bool $b") }
    fun takeInt(): Int {
        need(4)
        val v = ((data[pos].toInt() and 0xff) shl 24) or ((data[pos + 1].toInt() and 0xff) shl 16) or
            ((data[pos + 2].toInt() and 0xff) shl 8) or (data[pos + 3].toInt() and 0xff)
        pos += 4
        return v
    }
    fun takeLong(): Long { need(8); var v = 0L; for (i in 0 until 8) v = (v shl 8) or (data[pos + i].toLong() and 0xffL); pos += 8; return v }
    fun takeNullableLong(): Long? = when (val t = takeByte()) { 0 -> null; 1 -> takeLong(); else -> throw RecordFormatException("bad tag $t") }
    fun takeCount(minBytes: Int = 1): Int = takeInt().also { if (it < 0 || it.toLong() * minBytes > remaining) throw RecordFormatException("bad count $it") }
    fun takeString(): String { val n = takeLen(); return String(data, pos, n, Charsets.UTF_8).also { pos += n } }
    fun takeNullableString(): String? { val n = takeInt(); if (n == -1) return null; checkLen(n); return String(data, pos, n, Charsets.UTF_8).also { pos += n } }
    fun takeRaw(): ByteArray { val n = takeLen(); return data.copyOfRange(pos, pos + n).also { pos += n } }
    fun takeFixedBytes(length: Int): ByteArray { need(length); return data.copyOfRange(pos, pos + length).also { pos += length } }
    fun <T : Enum<T>> takeEnum(values: Array<T>): T = takeByte().let { values.getOrNull(it) ?: throw RecordFormatException("bad enum $it") }
    private fun takeLen(): Int = takeInt().also(::checkLen)
    private fun checkLen(n: Int) { if (n < 0 || n > remaining) throw RecordFormatException("bad length $n for $remaining bytes") }
    private fun need(n: Int) { if (n < 0 || remaining < n) throw RecordFormatException("truncated snapshot: need $n, have $remaining") }
}
