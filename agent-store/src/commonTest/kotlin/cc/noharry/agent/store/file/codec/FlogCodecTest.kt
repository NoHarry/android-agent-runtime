package cc.noharry.agent.store.file.codec

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.file.platform.FlogPaths
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FlogCodecTest {
    @Test
    fun crc32cMatchesRfc3720VectorAndIncrementalUpdates() {
        val sample = "123456789".encodeToByteArray()
        assertEquals(0xE3069283.toInt(), Crc32c.compute(sample))
        assertEquals(0, Crc32c.compute(ByteArray(0)))

        val big = ByteArray(1031) { (it * 31 + 7).toByte() }
        val whole = Crc32c.compute(big)
        var acc = Crc32c.INITIAL
        acc = Crc32c.update(acc, big, 0, 1)
        acc = Crc32c.update(acc, big, 1, 7)
        acc = Crc32c.update(acc, big, 8, 513)
        acc = Crc32c.update(acc, big, 521, big.size - 521)
        assertEquals(whole, Crc32c.finalize(acc))
    }

    @Test
    fun streamingSha256MatchesFipsVectorsAndSingleShot() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", FlogHashing.sha256Hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", FlogHashing.sha256Hex("abc".encodeToByteArray()))
        val payload = ByteArray(5000) { (it * 13).toByte() }
        val stream = StreamingSha256()
        stream.update(payload, 0, 1234)
        stream.update(payload, 1234, 2000)
        stream.update(payload, 3234, payload.size - 3234)
        assertEquals(FlogHashing.sha256Hex(payload), stream.digestHex())
    }

    @Test
    fun frameCodecEncodesExactOffsetsSectorPaddingAndBoundPubMarker() {
        val hash = FlogHashing.treeIdHash16(TreeId("tree-alpha"))
        val payload = "hello-flog".encodeToByteArray()
        for (startOffset in listOf(0L, 16L, 4000L, 4088L, 4096L)) {
            val enc = FlogFrameCodec.encodeFrame(
                frameKind = FlogWireFormat.FRAME_KIND_COMMIT,
                flags = FlogWireFormat.FLAG_BARRIER or FlogWireFormat.FLAG_HAS_SUMMARY_DELTA,
                treeIdHash = hash,
                treeRevision = 7L,
                ownerEpoch = 3L,
                prevFrameOffset = if (startOffset == 0L) -1L else 0L,
                payload = payload,
                frameOffset = startOffset,
                alignToSector = true,
            )
            assertEquals(0L, (startOffset + enc.bytes.size) % FlogWireFormat.SECTOR_ALIGN_BYTES)
            val decoded = assertIs<FrameDecodeResult.Ok>(FlogFrameCodec.decodeFrame(enc.bytes, 0, startOffset)).frame
            assertEquals(enc.header, decoded.header)
            assertContentEquals(payload, decoded.payload)
            assertEquals(enc.payloadChecksum, decoded.trailer.payloadChecksum)

            val pub = FlogFrameCodec.encodePubMarker(7L, enc.header.headerChecksum, enc.payloadChecksum)
            assertEquals(16, pub.size)
            assertIs<PubDecodeResult.Valid>(
                FlogFrameCodec.decodePubMarker(pub, 0, 7L, enc.header.headerChecksum, enc.payloadChecksum),
            )
            assertIs<PubDecodeResult.InvalidBinding>(
                FlogFrameCodec.decodePubMarker(pub, 0, 8L, enc.header.headerChecksum, enc.payloadChecksum),
            )
            assertIs<PubDecodeResult.InvalidBinding>(
                FlogFrameCodec.decodePubMarker(pub, 0, 7L, enc.header.headerChecksum xor 1, enc.payloadChecksum),
            )
            assertIs<PubDecodeResult.InvalidBinding>(
                FlogFrameCodec.decodePubMarker(pub, 0, 7L, enc.header.headerChecksum, enc.payloadChecksum xor 1),
            )
        }
    }

    @Test
    fun frameCodecDistinguishesIncompleteCorruptAndUnsupportedVersionOrCodec() {
        val hash = FlogHashing.treeIdHash16(TreeId("tree-err"))
        val enc = FlogFrameCodec.encodeFrame(
            frameKind = FlogWireFormat.FRAME_KIND_COMMIT,
            flags = FlogWireFormat.FLAG_BARRIER,
            treeIdHash = hash,
            treeRevision = 1L,
            ownerEpoch = 1L,
            prevFrameOffset = -1L,
            payload = "payload-data".encodeToByteArray(),
            frameOffset = 0L,
            alignToSector = true,
        )
        assertIs<FrameDecodeResult.Incomplete>(FlogFrameCodec.decodeFrame(enc.bytes.copyOf(20)))
        assertIs<FrameDecodeResult.Incomplete>(FlogFrameCodec.decodeFrame(enc.bytes.copyOf(enc.bytes.size - 1)))

        val badHeader = enc.bytes.copyOf().also { it[35] = (it[35].toInt() xor 1).toByte() }
        assertIs<HeaderDecodeResult.BadChecksum>(FlogFrameCodec.decodeHeader(badHeader))

        val badPayload = enc.bytes.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertTrue(assertIs<FrameDecodeResult.Corrupt>(FlogFrameCodec.decodeFrame(badPayload)).headerValid)

        val badPad = enc.bytes.copyOf().also { it[64 + enc.header.payloadLen] = 0x55 }
        assertTrue(assertIs<FrameDecodeResult.Corrupt>(FlogFrameCodec.decodeFrame(badPad)).headerValid)

        val v2 = enc.bytes.copyOf().also {
            putShortBe(it, 4, 2)
            putIntBe(it, 60, Crc32c.compute(it, 0, 60))
        }
        assertIs<HeaderDecodeResult.UnsupportedFormat>(FlogFrameCodec.decodeHeader(v2))

        val deflate = enc.bytes.copyOf().also {
            it[7] = FlogWireFormat.CODEC_DEFLATE
            putIntBe(it, 60, Crc32c.compute(it, 0, 60))
        }
        assertIs<HeaderDecodeResult.UnsupportedFormat>(FlogFrameCodec.decodeHeader(deflate))
    }

    @Test
    fun lockEpochHeaderRoundTripsAndRejectsCorruption() {
        val raw = FlogFrameCodec.encodeLockEpoch(99L)
        assertEquals(99L, FlogFrameCodec.decodeLockEpoch(raw))
        val flipped = raw.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        assertNull(FlogFrameCodec.decodeLockEpoch(flipped))
        assertNull(FlogFrameCodec.decodeLockEpoch(raw.copyOf(8)))
    }

    @Test
    fun dataAndTailSummaryPayloadsRoundTrip() {
        val streamA = StreamId("sess-a")
        val chunk = DataChunkPayload(streamA, ObjectId("obj-1"), logicalChunkIndex = 2, sliceIndex = 1, data = ByteArray(1024) { it.toByte() })
        assertEquals(chunk, FlogPayloadCodec.decodeDataPayload(FlogPayloadCodec.encodeDataPayload(chunk)))

        val tail = TailSummaryPayload(
            writtenAtEpochMillis = 300L,
            lastCommitFrameOffset = 1024L,
            prevSummaryOffset = -1L,
            pendingWorkCount = 2,
            summaries = listOf(SessionSummaryRecord(SessionId("sess-a"), TreeId("tree-1"), title = "T", pinned = true, headSeq = 1L, treeRevision = 3L)),
            windows = listOf(TailSummaryWindow(streamA, 1L, 5L, 64L)),
        )
        assertEquals(tail, FlogPayloadCodec.decodeTailSummaryPayload(FlogPayloadCodec.encodeTailSummaryPayload(tail)))
    }

    @Test
    fun commitPayloadAndO1EventSeekRoundTrip() {
        val streamA = StreamId("sess-a")
        val streamB = StreamId("sess-b")
        val blob = ByteArray(1024) { it.toByte() }
        val ev1 = StoredEvent(streamA, 1L, 3L, TurnId("t1"), "sp1", "user.message", 100L, """{"text":"hi"}""")
        val ev2 = StoredEvent(streamB, 1L, 3L, null, null, "child.created", 101L, """{"ok":true}""")
        val commit = CommitPayload(
            committedAtEpochMillis = 200L,
            lastSummaryOffset = 512L,
            operationId = OperationId("op-1"),
            inputDigest = "digest-1",
            authorityKind = FlogWireFormat.AUTHORITY_TREE_OWNER,
            heads = listOf(CommitHeadEntry(streamA, 0L, 1L), CommitHeadEntry(streamB, 0L, 1L)),
            events = listOf(ev1, ev2),
            objectManifests = listOf(
                ObjectManifestEntry(
                    streamA, ObjectId("obj-1"), "application/octet-stream", 1024L, FlogHashing.sha256Hex(blob),
                    listOf(ObjectSliceLocator(dataFrameOffset = 128L, byteLen = 1024, chunkCrc32c = Crc32c.compute(blob))),
                ),
            ),
            workChanges = listOf(
                WorkChange.Enqueue(DeliveryId("d1"), streamA, "report", """{"k":1}""", 200L),
                WorkChange.Claim(DeliveryId("d1"), "tok-1", "worker-1", 201L),
                WorkChange.Consume(DeliveryId("d1"), "tok-1", 202L),
                WorkChange.Complete(DeliveryId("d1"), null, 203L),
                WorkChange.Cancel(DeliveryId("d2"), "aborted", 204L),
            ),
            summaryPatch = SummaryPatch(
                sessionId = SessionId("sess-a"), alias = "main", workspaceId = "ws-1", title = "User Title",
                titleIsUserSet = true, pinned = true, updatedAtEpochMillis = 200L,
                createdSessions = listOf(NewSessionSummary(SessionId("sess-b"), SessionId("sess-a"), title = "Sub", createdAtEpochMillis = 200L)),
                additionalPatches = listOf(SummaryPatch(sessionId = SessionId("sess-b"), clearTitle = true)),
            ),
            markDeleted = true,
        )
        val encoded = FlogPayloadCodec.encodeCommitPayload(commit)
        assertEquals(commit.copy(eventDirectory = encoded.eventDirectory), FlogPayloadCodec.decodeCommitPayload(encoded.bytes, treeRevision = 3L))
        val dirEntry = encoded.eventDirectory[1]
        val slice = encoded.bytes.copyOfRange(dirEntry.relOffsetInPayload, dirEntry.relOffsetInPayload + dirEntry.byteLen)
        assertEquals(ev2, FlogPayloadCodec.decodeSingleEventRaw(slice, dirEntry.streamId, treeRevision = 3L))
    }

    @Test
    fun flogPathsRouteHostAndShardedTreesAndRejectUnsafeIds() {
        assertEquals("/p/host/owner.lock", FlogPaths.lockPath("/p", TreeId.HOST))
        assertEquals("/p/host/events.flog", FlogPaths.flogPath("/p", TreeId.HOST))
        val tid = TreeId("tree-alpha-01")
        val bucket = FlogHashing.shardBucketHex(tid)
        assertEquals(2, bucket.length)
        assertEquals("/p/owners/$bucket/tree-alpha-01.lock", FlogPaths.lockPath("/p", tid))
        assertEquals("/p/trees/$bucket/tree-alpha-01.flog", FlogPaths.flogPath("/p", tid))
        assertNotEquals(FlogPaths.flogPath("/p", TreeId("tree-1")), FlogPaths.flogPath("/p", TreeId("tree-2")))
        assertFailsWith<IllegalArgumentException> { FlogPaths.validateTreeId(TreeId("UpperCase")) }
        assertFailsWith<IllegalArgumentException> { FlogPaths.validateTreeId(TreeId("a/b")) }
        assertFailsWith<IllegalArgumentException> { FlogPaths.validateTreeId(TreeId("a..b")) }
    }
}
