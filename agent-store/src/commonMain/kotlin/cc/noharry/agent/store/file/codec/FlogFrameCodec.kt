package cc.noharry.agent.store.file.codec

/**
 * Exact byte-level encoder/decoder for `.flog` v1 frames (64B header + payload + zero pad + 12B trailer),
 * 16B bound `PUB!` markers, and 16B `.lock` epoch headers.
 */
internal object FlogFrameCodec {
    fun computeBarrierPadLen(frameOffset: Long, payloadLen: Int, alignToSector: Boolean): Int {
        if (!alignToSector) return 0
        val unpaddedEnd = frameOffset + FlogWireFormat.FRAME_HEADER_BYTES + payloadLen + FlogWireFormat.FRAME_TRAILER_BYTES
        val rem = (unpaddedEnd % FlogWireFormat.SECTOR_ALIGN_BYTES).toInt()
        return if (rem == 0) 0 else FlogWireFormat.SECTOR_ALIGN_BYTES - rem
    }

    fun encodeFrame(
        frameKind: Byte,
        flags: Int,
        treeIdHash: ByteArray,
        treeRevision: Long,
        ownerEpoch: Long,
        prevFrameOffset: Long,
        payload: ByteArray,
        frameOffset: Long,
        alignToSector: Boolean = false,
        codec: Byte = FlogWireFormat.CODEC_RAW,
    ): EncodedFrame {
        require(treeIdHash.size == 16 && codec == FlogWireFormat.CODEC_RAW) { "Invalid hash size or non-RAW codec." }
        val maxPayload = FlogWireFormat.maxPayloadBytesForKind(frameKind)
        require(maxPayload > 0 && payload.size <= maxPayload) { "Payload ${payload.size} out of bounds ($maxPayload) for kind $frameKind." }
        require((flags and FlogWireFormat.KNOWN_FLAGS_MASK.inv()) == 0) { "Unknown flag bits in 0x${flags.toString(16)}." }
        val padLen = if (alignToSector && (flags and FlogWireFormat.FLAG_BARRIER) != 0 && frameKind != FlogWireFormat.FRAME_KIND_DATA) {
            computeBarrierPadLen(frameOffset, payload.size, true)
        } else 0
        val frameLen = FlogWireFormat.FRAME_HEADER_BYTES + payload.size + padLen + FlogWireFormat.FRAME_TRAILER_BYTES
        val out = ByteArray(frameLen)
        writeHeaderBytes(out, frameKind, codec, flags, padLen, payload.size, treeIdHash, treeRevision, ownerEpoch, prevFrameOffset)
        val headerCrc = Crc32c.compute(out, 0, 60)
        putIntBe(out, 60, headerCrc)
        payload.copyInto(out, FlogWireFormat.FRAME_HEADER_BYTES)
        val payloadCrc = Crc32c.compute(payload)
        val trailerOff = FlogWireFormat.FRAME_HEADER_BYTES + payload.size + padLen
        putIntBe(out, trailerOff, payloadCrc); putIntBe(out, trailerOff + 4, frameLen); putIntBe(out, trailerOff + 8, FlogWireFormat.MAGIC_GOLF)
        val header = FlogFrameHeader(
            FlogWireFormat.FORMAT_VERSION_V1, frameKind, codec, flags, padLen, payload.size,
            treeIdHash.copyOf(), treeRevision, ownerEpoch, prevFrameOffset, payload.size, headerCrc,
        )
        return EncodedFrame(out, header, payloadCrc)
    }

    fun encodePubMarker(revision: Long, headerChecksum: Int, payloadChecksum: Int): ByteArray =
        ByteArray(FlogWireFormat.PUB_MARKER_BYTES).also { out ->
            putIntBe(out, 0, FlogWireFormat.MAGIC_PUB)
            putLongBe(out, 4, revision)
            putIntBe(out, 12, Crc32c.boundPubChecksum(revision, headerChecksum, payloadChecksum))
        }

    fun decodeHeader(bytes: ByteArray, offset: Int = 0): HeaderDecodeResult {
        if (bytes.size - offset < FlogWireFormat.FRAME_HEADER_BYTES) return HeaderDecodeResult.Incomplete
        if (getIntBe(bytes, offset) != FlogWireFormat.MAGIC_FLOG) return HeaderDecodeResult.BadMagic
        val storedCrc = getIntBe(bytes, offset + 60)
        val actualCrc = Crc32c.compute(bytes, offset, 60)
        if (storedCrc != actualCrc) return HeaderDecodeResult.BadChecksum(storedCrc, actualCrc)
        return parseValidatedHeader(bytes, offset, storedCrc)
    }

    fun decodeFrame(bytes: ByteArray, offset: Int = 0, fileOffset: Long = offset.toLong()): FrameDecodeResult {
        val header = when (val h = decodeHeader(bytes, offset)) {
            is HeaderDecodeResult.Ok -> h.header
            HeaderDecodeResult.Incomplete -> return FrameDecodeResult.Incomplete("Truncated frame header.")
            HeaderDecodeResult.BadMagic -> return FrameDecodeResult.Corrupt("Invalid frame magic.", headerValid = false)
            is HeaderDecodeResult.BadChecksum -> return FrameDecodeResult.Corrupt("Header CRC mismatch.", headerValid = false)
            is HeaderDecodeResult.UnsupportedFormat -> return FrameDecodeResult.UnsupportedFormat(h.reason)
        }
        if (bytes.size - offset < header.frameLen) {
            return FrameDecodeResult.Incomplete("Truncated frame body: need ${header.frameLen}, have ${bytes.size - offset}.")
        }
        return verifyFrameBody(bytes, offset, fileOffset, header)
    }

    fun decodePubMarker(
        bytes: ByteArray,
        offset: Int = 0,
        expectedPrevRevision: Long,
        expectedHeaderChecksum: Int,
        expectedPayloadChecksum: Int,
    ): PubDecodeResult {
        val rem = bytes.size - offset
        if (rem < 4) return PubDecodeResult.Incomplete
        if (getIntBe(bytes, offset) != FlogWireFormat.MAGIC_PUB) return PubDecodeResult.NotPub
        if (rem < FlogWireFormat.PUB_MARKER_BYTES) return PubDecodeResult.Incomplete
        val rev = getLongBe(bytes, offset + 4)
        val storedCrc = getIntBe(bytes, offset + 12)
        if (rev != expectedPrevRevision) return PubDecodeResult.InvalidBinding("PUB! rev $rev != $expectedPrevRevision.")
        val expectedCrc = Crc32c.boundPubChecksum(rev, expectedHeaderChecksum, expectedPayloadChecksum)
        if (storedCrc != expectedCrc) return PubDecodeResult.InvalidBinding("PUB! checksum mismatch.")
        return PubDecodeResult.Valid(FlogPubMarker(rev, storedCrc))
    }

    fun decodeTrailerAt(bytes: ByteArray, trailerOffset: Int): FlogFrameTrailer? {
        if (trailerOffset < 0 || trailerOffset + FlogWireFormat.FRAME_TRAILER_BYTES > bytes.size) return null
        val endMagic = getIntBe(bytes, trailerOffset + 8)
        if (endMagic != FlogWireFormat.MAGIC_GOLF) return null
        return FlogFrameTrailer(getIntBe(bytes, trailerOffset), getIntBe(bytes, trailerOffset + 4), endMagic)
    }

    fun encodeLockEpoch(epoch: Long): ByteArray {
        require(epoch >= 0L) { "epoch must be non-negative." }
        return ByteArray(FlogWireFormat.LOCK_EPOCH_BYTES).also { out ->
            putIntBe(out, 0, FlogWireFormat.MAGIC_LOCK_EPOCH)
            putLongBe(out, 4, epoch)
            putIntBe(out, 12, Crc32c.lockEpochChecksum(epoch))
        }
    }

    fun decodeLockEpoch(bytes: ByteArray): Long? {
        if (bytes.size < FlogWireFormat.LOCK_EPOCH_BYTES || getIntBe(bytes, 0) != FlogWireFormat.MAGIC_LOCK_EPOCH) return null
        val epoch = getLongBe(bytes, 4)
        return epoch.takeIf { it >= 0L && getIntBe(bytes, 12) == Crc32c.lockEpochChecksum(it) }
    }

    private fun writeHeaderBytes(
        out: ByteArray, kind: Byte, codec: Byte, flags: Int, padLen: Int, payloadLen: Int,
        treeIdHash: ByteArray, treeRevision: Long, ownerEpoch: Long, prevFrameOffset: Long,
    ) {
        putIntBe(out, 0, FlogWireFormat.MAGIC_FLOG); putShortBe(out, 4, FlogWireFormat.FORMAT_VERSION_V1)
        out[6] = kind; out[7] = codec; putShortBe(out, 8, flags); putShortBe(out, 10, padLen)
        putIntBe(out, 12, payloadLen); treeIdHash.copyInto(out, 16); putLongBe(out, 32, treeRevision)
        putLongBe(out, 40, ownerEpoch); putLongBe(out, 48, prevFrameOffset); putIntBe(out, 56, payloadLen)
    }

    private fun parseValidatedHeader(bytes: ByteArray, offset: Int, storedCrc: Int): HeaderDecodeResult {
        val version = getU16Be(bytes, offset + 4)
        if (version != FlogWireFormat.FORMAT_VERSION_V1) return HeaderDecodeResult.UnsupportedFormat("Unsupported formatVersion=$version.")
        val kind = bytes[offset + 6]
        val maxPayload = FlogWireFormat.maxPayloadBytesForKind(kind)
        if (maxPayload == 0) return HeaderDecodeResult.UnsupportedFormat("Unsupported frameKind=$kind.")
        val codec = bytes[offset + 7]
        if (codec != FlogWireFormat.CODEC_RAW) return HeaderDecodeResult.UnsupportedFormat("Unsupported codec=$codec.")
        val flags = getU16Be(bytes, offset + 8)
        if ((flags and FlogWireFormat.KNOWN_FLAGS_MASK.inv()) != 0) return HeaderDecodeResult.UnsupportedFormat("Unknown flags=0x${flags.toString(16)}.")
        val padLen = getU16Be(bytes, offset + 10)
        if (padLen > FlogWireFormat.MAX_TRAILING_PAD_LEN || (kind == FlogWireFormat.FRAME_KIND_DATA && padLen != 0)) {
            return HeaderDecodeResult.UnsupportedFormat("Invalid trailingPadLen=$padLen for kind=$kind.")
        }
        val payloadLen = getIntBe(bytes, offset + 12)
        val uncompressedLen = getIntBe(bytes, offset + 56)
        if (payloadLen < 0 || uncompressedLen < 0 || payloadLen != uncompressedLen || uncompressedLen > maxPayload) {
            return HeaderDecodeResult.UnsupportedFormat("Invalid lengths payload=$payloadLen uncompressed=$uncompressedLen.")
        }
        val rev = getLongBe(bytes, offset + 32); val epoch = getLongBe(bytes, offset + 40); val prev = getLongBe(bytes, offset + 48)
        if (rev < 0L || epoch < 0L || prev < -1L) return HeaderDecodeResult.UnsupportedFormat("Negative header metadata.")
        val hash = bytes.copyOfRange(offset + 16, offset + 32)
        return HeaderDecodeResult.Ok(FlogFrameHeader(version, kind, codec, flags, padLen, payloadLen, hash, rev, epoch, prev, uncompressedLen, storedCrc))
    }

    private fun verifyFrameBody(bytes: ByteArray, offset: Int, fileOffset: Long, header: FlogFrameHeader): FrameDecodeResult {
        val payloadStart = offset + FlogWireFormat.FRAME_HEADER_BYTES
        val padStart = payloadStart + header.payloadLen
        val trailerStart = padStart + header.trailingPadLen
        val trailer = decodeTrailerAt(bytes, trailerStart) ?: return FrameDecodeResult.Corrupt("Missing trailer endMagic.", headerValid = true)
        if (trailer.frameLen != header.frameLen) return FrameDecodeResult.Corrupt("Trailer frameLen mismatch.", headerValid = true)
        for (i in padStart until trailerStart) {
            if (bytes[i] != 0.toByte()) return FrameDecodeResult.Corrupt("Non-zero trailingPad byte.", headerValid = true)
        }
        if (Crc32c.compute(bytes, payloadStart, header.payloadLen) != trailer.payloadChecksum) {
            return FrameDecodeResult.Corrupt("Payload CRC mismatch.", headerValid = true)
        }
        return FrameDecodeResult.Ok(DecodedFrame(fileOffset, header, bytes.copyOfRange(payloadStart, padStart), trailer))
    }
}

internal fun putShortBe(dst: ByteArray, off: Int, v: Int) { dst[off] = ((v ushr 8) and 0xFF).toByte(); dst[off + 1] = (v and 0xFF).toByte() }
internal fun putIntBe(dst: ByteArray, off: Int, v: Int) {
    dst[off] = ((v ushr 24) and 0xFF).toByte(); dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
    dst[off + 2] = ((v ushr 8) and 0xFF).toByte(); dst[off + 3] = (v and 0xFF).toByte()
}
internal fun putLongBe(dst: ByteArray, off: Int, v: Long) { putIntBe(dst, off, (v ushr 32).toInt()); putIntBe(dst, off + 4, v.toInt()) }
internal fun getU16Be(src: ByteArray, off: Int): Int = ((src[off].toInt() and 0xFF) shl 8) or (src[off + 1].toInt() and 0xFF)
internal fun getIntBe(src: ByteArray, off: Int): Int = ((src[off].toInt() and 0xFF) shl 24) or
    ((src[off + 1].toInt() and 0xFF) shl 16) or ((src[off + 2].toInt() and 0xFF) shl 8) or (src[off + 3].toInt() and 0xFF)
internal fun getLongBe(src: ByteArray, off: Int): Long = (getIntBe(src, off).toLong() shl 32) or (getIntBe(src, off + 4).toLong() and 0xFFFFFFFFL)
