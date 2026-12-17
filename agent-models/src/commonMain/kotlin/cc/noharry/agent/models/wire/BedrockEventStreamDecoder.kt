package cc.noharry.agent.models.wire

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode

/** Decoded AWS `application/vnd.amazon.eventstream` message frame. */
internal data class AwsEventStreamMessage(
    val headers: Map<String, String>,
    val payload: ByteArray,
) {
    val eventType: String? get() = headers[":event-type"]
    val messageType: String? get() = headers[":message-type"]
    val exceptionType: String? get() = headers[":exception-type"]
}

/**
 * Pure-KMP incremental decoder for AWS EventStream binary frames used by Bedrock `converse-stream`.
 * Frame layout: `[totalLength:4][headersLength:4][preludeCrc:4][headers:headersLength][payload:...][msgCrc:4]`.
 */
internal class BedrockEventStreamDecoder {
    private var frame = ByteArray(PRELUDE_BYTES)
    private var buffered = 0
    private var required = PRELUDE_BYTES

    fun feed(chunk: ByteArray): List<AwsEventStreamMessage> {
        val out = mutableListOf<AwsEventStreamMessage>()
        var offset = 0
        while (offset < chunk.size) {
            val count = minOf(required - buffered, chunk.size - offset)
            chunk.copyInto(frame, buffered, offset, offset + count)
            buffered += count
            offset += count
            if (buffered == required) decodeFrame()?.let(out::add)
        }
        return out
    }

    fun finish() {
        if (buffered != 0) malformed("truncated frame")
    }

    // Validate the lengths before reserving space for the rest of a frame.
    private fun decodeFrame(): AwsEventStreamMessage? {
        if (buffered == PRELUDE_BYTES) {
            if (crc32(frame, 8) != readInt32Be(frame, 8)) malformed("prelude CRC32 mismatch")
            val total = readInt32Be(frame, 0)
            if (total !in MIN_FRAME_BYTES..MAX_FRAME_BYTES) malformed("invalid frame length")
            if (readInt32Be(frame, 4) !in 0..(total - MIN_FRAME_BYTES)) malformed("invalid headers length")
            required = total
            if (frame.size < total) frame = frame.copyOf(total)
            return null
        }
        val payloadEnd = required - 4
        if (crc32(frame, payloadEnd) != readInt32Be(frame, payloadEnd)) malformed("message CRC32 mismatch")
        val headersEnd = PRELUDE_BYTES + readInt32Be(frame, 4)
        val headers = parseHeaders(headersEnd)
        val payload = frame.copyOfRange(headersEnd, payloadEnd)
        buffered = 0
        required = PRELUDE_BYTES
        return AwsEventStreamMessage(headers, payload)
    }

    private fun parseHeaders(end: Int): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        // Include headers whose binary values we skip, too.
        val seen = mutableSetOf<String>()
        var pos = PRELUDE_BYTES
        fun take(count: Int): Int {
            if (count > end - pos) malformed("header exceeds declared bounds")
            val start = pos
            pos += count
            return start
        }
        while (pos < end) {
            val length = frame[take(1)].toInt() and 0xff
            if (length == 0) malformed("empty header name")
            val nameStart = take(length)
            val name = frame.decodeToString(nameStart, pos)
            if (!seen.add(name)) malformed("duplicate header")
            val type = frame[take(1)].toInt() and 0xff
            when (type) {
                0, 1 -> headers[name] = (type == 0).toString()
                2 -> headers[name] = frame[take(1)].toString()
                3 -> headers[name] = readInt16Be(frame, take(2)).toString()
                4 -> headers[name] = readInt32Be(frame, take(4)).toString()
                5, 8 -> take(8)
                6, 7 -> {
                    val size = readUInt16Be(frame, take(2))
                    val start = take(size)
                    if (type == 7) headers[name] = frame.decodeToString(start, pos)
                }
                9 -> take(16)
                else -> malformed("unsupported header type")
            }
        }
        return headers
    }

    companion object {
        private const val PRELUDE_BYTES = 12
        private const val MIN_FRAME_BYTES = 16
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        private fun malformed(reason: String): Nothing = throw ModelClientException(
            RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, false, "Invalid AWS EventStream: $reason.",
        )

        // Reflected IEEE 802.3 polynomial, with initial and final all-ones XOR.
        private val crcTable = IntArray(256) { index ->
            var value = index
            repeat(8) {
                value = (value ushr 1) xor (if (value and 1 == 0) 0 else 0xedb88320.toInt())
            }
            value
        }

        internal fun crc32(bytes: ByteArray, end: Int): Int {
            var crc = -1
            for (i in 0 until end) {
                crc = (crc ushr 8) xor crcTable[(crc xor bytes[i].toInt()) and 0xff]
            }
            return crc.inv()
        }

        /** Encodes one minimal AWS EventStream frame (for KMP unit tests & fixture generation). */
        internal fun encodeTestFrame(eventType: String, payloadJson: String, messageType: String = "event"): ByteArray {
            val headersBytes = encodeStringHeader(":message-type", messageType) +
                encodeStringHeader(":event-type", eventType)
            val payloadBytes = payloadJson.encodeToByteArray()
            val totalLength = 12 + headersBytes.size + payloadBytes.size + 4
            val out = ByteArray(totalLength)
            writeInt32Be(out, 0, totalLength)
            writeInt32Be(out, 4, headersBytes.size)
            writeInt32Be(out, 8, crc32(out, 8))
            headersBytes.copyInto(out, 12)
            payloadBytes.copyInto(out, 12 + headersBytes.size)
            writeInt32Be(out, totalLength - 4, crc32(out, totalLength - 4))
            return out
        }

        private fun encodeStringHeader(name: String, value: String): ByteArray {
            val nb = name.encodeToByteArray()
            val vb = value.encodeToByteArray()
            val out = ByteArray(1 + nb.size + 1 + 2 + vb.size)
            out[0] = nb.size.toByte()
            nb.copyInto(out, 1)
            out[1 + nb.size] = 7
            out[2 + nb.size] = ((vb.size ushr 8) and 0xFF).toByte()
            out[3 + nb.size] = (vb.size and 0xFF).toByte()
            vb.copyInto(out, 4 + nb.size)
            return out
        }

        private fun readInt32Be(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

        private fun readUInt16Be(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

        private fun readInt16Be(b: ByteArray, o: Int): Short = readUInt16Be(b, o).toShort()

        private fun writeInt32Be(b: ByteArray, o: Int, v: Int) {
            b[o] = (v ushr 24).toByte()
            b[o + 1] = (v ushr 16).toByte()
            b[o + 2] = (v ushr 8).toByte()
            b[o + 3] = v.toByte()
        }
    }
}
