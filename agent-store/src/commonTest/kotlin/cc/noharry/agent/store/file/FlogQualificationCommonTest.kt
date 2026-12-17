package cc.noharry.agent.store.file

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.CreateTreeResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.PendingObject
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StageChunkResult
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.codec.Crc32c
import cc.noharry.agent.store.file.codec.FlogFrameCodec
import cc.noharry.agent.store.file.codec.FlogWireFormat
import cc.noharry.agent.store.file.codec.putIntBe
import cc.noharry.agent.store.file.codec.putLongBe
import cc.noharry.agent.store.file.codec.putShortBe
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.store.file.platform.FlogPaths
import cc.noharry.agent.store.file.platform.StorageDiskFullException
import cc.noharry.agent.store.file.platform.StorageIoException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest

/** Qualification gates Q3 (8 crash boundaries), Q4 (4 KiB sector-tear), Q5 (ENOSPC), Q6 (corruption), Q7, Q10. */
@ExperimentalAgentRuntimeApi
class FlogQualificationCommonTest {
    private val root = "/qual"
    private val treeId = TreeId("tree-q")
    private val sessionId = SessionId("sess-q")
    private val streamId = StreamId.forSession(sessionId)

    private fun newStore(fs: InMemoryFaultFileStore, align: Boolean = true, mode: DurabilityMode = DurabilityMode.BARRIER_SYNC) =
        FlogSessionStore(root, FlogConfig(defaultDurability = mode, sectorAlignBarriers = align), fs, Dispatchers.Default)

    private suspend fun seedBaseTree(fs: InMemoryFaultFileStore, align: Boolean = true): FlogSessionStore {
        val store = newStore(fs, align)
        assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(treeId, sessionId, title = "Base", createdAtEpochMillis = 10L)))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val res = store.commit(
            treeId,
            SessionChange(
                OperationId("op-base"), "d-base", WriteAuthority.TreeOwner(treeId, lease.epoch),
                events = listOf(PendingEvent(streamId, "turn.started", "{\"n\":1}", TurnId("t1"), null, 20L)),
                committedAtEpochMillis = 20L,
            ),
        )
        assertIs<CommitResult.Committed>(res)
        lease.release()
        return store
    }

    @Test
    fun q3_all8CrashBoundariesRecoverWithoutAcknowledgedDataLoss() = runTest {
        val cases = listOf(
            "mid-header" to (false to object : FaultInterceptor {
                override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int =
                    if (path.endsWith(".flog")) 30 else bytes.size
            }),
            "mid-payload" to (false to object : FaultInterceptor {
                override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int =
                    if (path.endsWith(".flog") && bytes.size > 70) bytes.size - 10 else bytes.size
            }),
            "post-write-pre-force" to (true to object : FaultInterceptor {
                override fun beforeForce(path: String) { throw SimulatedCrashException("pre-force") }
            }),
            "post-force-pre-pub" to (true to object : FaultInterceptor {
                override fun afterForce(path: String) { throw SimulatedCrashException("pre-pub") }
            }),
            "mid-pub" to (true to object : FaultInterceptor {
                override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int =
                    if (bytes.size == FlogWireFormat.PUB_MARKER_BYTES) 7 else bytes.size
            }),
        )
        for ((label, spec) in cases) verifySingleCrashBoundary(label, spec.first, spec.second)
    }

    private suspend fun verifySingleCrashBoundary(label: String, expectPromoted: Boolean, hook: FaultInterceptor) {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs).close()
        val s2 = newStore(fs)
        val lease = assertIs<AcquireResult.Acquired>(s2.acquire(treeId)).lease
        fs.interceptor = hook
        assertFailsWith<SimulatedCrashException>("Expected crash for $label") {
            s2.commit(
                treeId,
                SessionChange(
                    OperationId("op-crash"), "d-crash", WriteAuthority.TreeOwner(treeId, lease.epoch),
                    events = listOf(PendingEvent(streamId, "ev", "{\"c\":\"$label\"}", TurnId("t2"), null, 30L)),
                ),
            )
        }
        fs.interceptor = null
        fs.simulateCrashResetLocks()

        val recovered = newStore(fs)
        val rLease = assertIs<AcquireResult.Acquired>(recovered.acquire(treeId)).lease
        val events = recovered.loadEvents(treeId, streamId)
        assertEquals("turn.started", events.first().type, "Base event lost in $label")
        assertEquals(if (expectPromoted) 2 else 1, events.size, "Unexpected count in $label")
        if (expectPromoted) {
            val retry = recovered.commit(treeId, SessionChange(OperationId("op-crash"), "d-crash", WriteAuthority.TreeOwner(treeId, rLease.epoch)))
            assertIs<CommitResult.Duplicate>(retry, "Idempotency failed in $label")
        }
        rLease.release()
        recovered.close()
    }

    @Test
    fun q3_abandonedDataStagingAndCatalogCrashRecoverCleanly() = runTest {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs).close()
        val s2 = newStore(fs)
        val lease = assertIs<AcquireResult.Acquired>(s2.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val chunk = ByteArray(1024) { (it and 0xFF).toByte() }
        assertIs<StageChunkResult.Staged>(s2.stageObjectChunk(treeId, auth, streamId, ObjectId("abandoned"), 0, chunk))
        fs.interceptor = object : FaultInterceptor {
            override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int = 20
        }
        assertFailsWith<SimulatedCrashException> {
            s2.stageObjectChunk(treeId, auth, streamId, ObjectId("abandoned"), 1, chunk)
        }
        fs.interceptor = null
        fs.simulateCrashResetLocks()

        // Also corrupt catalog.bin to simulate boundary #8 mid-catalog crash.
        fs.setRawBytes(FlogPaths.catalogPath(root), byteArrayOf(1, 2, 3, 4))
        val recovered = newStore(fs)
        val rLease = assertIs<AcquireResult.Acquired>(recovered.acquire(treeId)).lease
        assertEquals(1, recovered.loadEvents(treeId, streamId).size)
        assertNull(recovered.readObject(treeId, streamId, ObjectId("abandoned")))
        recovered.awaitCatalogReady()
        assertEquals(1, recovered.listSessions().items.size)
        rLease.release()
        recovered.close()
    }

    @Test
    fun q4_4kSectorAlignedBarriersHaveZeroCorruptionsAcross1000Seeds() = runTest {
        var alignedCorruptions = 0
        var unalignedCorruptions = 0
        for (seed in 0 until 1000) {
            if (runPowerCutSeed(seed, align = true)) alignedCorruptions++
            if (seed < 100 && runPowerCutSeed(seed, align = false)) unalignedCorruptions++
        }
        assertEquals(0, alignedCorruptions, "Aligned barriers must have 0/1000 corruptions")
        assertTrue(unalignedCorruptions > 0, "Unaligned simulator must detect sector-tear hazard ($unalignedCorruptions/100)")
    }

    private suspend fun runPowerCutSeed(seed: Int, align: Boolean): Boolean {
        val fs = InMemoryFaultFileStore()
        val store = newStore(fs, align = align)
        assertIs<CreateTreeResult.Created>(store.createTree(CreateTreeRequest(treeId, sessionId, createdAtEpochMillis = 1L)))
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("ack-1"), "d1", auth, events = listOf(PendingEvent(streamId, "ack", "{}", null, null, 2L)))),
        )
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("buf-2"), "d2", auth, durability = DurabilityMode.NO_SYNC, events = listOf(PendingEvent(streamId, "buf", "{}", null, null, 3L)))),
        )
        fs.simulatePowerCut4k(FlogPaths.flogPath(root, treeId), seed)
        val reopened = newStore(fs, align = align)
        val acq = reopened.acquire(treeId)
        val failed = acq !is AcquireResult.Acquired || reopened.loadEvents(treeId, streamId).firstOrNull()?.type != "ack"
        if (acq is AcquireResult.Acquired) acq.lease.release()
        reopened.close()
        return failed
    }

    @Test
    fun q4_case2UnalignedNonBarrierRecoveryPromotesVia4kAlignedTailSummary() = runTest {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs, align = true).close()
        val s2 = newStore(fs, align = true)
        val lease = assertIs<AcquireResult.Acquired>(s2.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        // Buffered NO_SYNC commit leaves unaligned non-barrier COMMIT at EOF.
        assertIs<CommitResult.Committed>(
            s2.commit(treeId, SessionChange(OperationId("buf-unaligned"), "db", auth, durability = DurabilityMode.NO_SYNC, events = listOf(PendingEvent(streamId, "unaligned", "{}", null, null, 40L)))),
        )
        fs.simulateCrashResetLocks()

        val recovered = newStore(fs, align = true)
        val rLease = assertIs<AcquireResult.Acquired>(recovered.acquire(treeId)).lease
        val raw = fs.rawBytes(FlogPaths.flogPath(root, treeId))
        val pubStart = raw.size - FlogWireFormat.PUB_MARKER_BYTES
        assertEquals(0, pubStart % FlogWireFormat.SECTOR_ALIGN_BYTES, "Case 2 must align promoted TAIL_SUMMARY end to 4096")
        assertEquals(2, recovered.loadEvents(treeId, streamId).size)
        rLease.release()
        recovered.close()
    }

    @Test
    fun q5_enospcFailsClosedWithoutCorruptingPriorRevisions() = runTest {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs).close()
        val store = newStore(fs)

        // (1) ENOSPC mid-DATA staging -> release -> re-acquire recovers cleanly.
        val l1 = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        fs.interceptor = InMemoryFaultFileStore.enospcInterceptor(".flog", failOnAppendCall = 1)
        assertFailsWith<StorageDiskFullException> {
            store.stageObjectChunk(treeId, WriteAuthority.TreeOwner(treeId, l1.epoch), streamId, ObjectId("enospc-blob"), 0, ByteArray(128) { 7 })
        }
        fs.interceptor = null; l1.release()

        // (2) ENOSPC mid-COMMIT -> release -> re-acquire recovers cleanly without receipt.
        val l2 = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        fs.interceptor = InMemoryFaultFileStore.enospcInterceptor(".flog", failOnAppendCall = 1)
        assertFailsWith<StorageDiskFullException> {
            store.commit(treeId, SessionChange(OperationId("op-full"), "df", WriteAuthority.TreeOwner(treeId, l2.epoch), events = listOf(PendingEvent(streamId, "full", "{}", null, null, 50L))))
        }
        fs.interceptor = null; l2.release()

        // (3) ENOSPC on PUB! after synced COMMIT -> release -> next owner promotes via Case 2.
        val l3 = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        fs.interceptor = InMemoryFaultFileStore.enospcInterceptor(".flog", failOnAppendCall = 2)
        assertFailsWith<StorageDiskFullException> {
            store.commit(treeId, SessionChange(OperationId("op-pub-full"), "dp", WriteAuthority.TreeOwner(treeId, l3.epoch), events = listOf(PendingEvent(streamId, "pubfull", "{}", null, null, 55L))))
        }
        fs.interceptor = null; l3.release(); store.close()

        val reopened = newStore(fs)
        val rLease = assertIs<AcquireResult.Acquired>(reopened.acquire(treeId)).lease
        assertEquals(2, reopened.loadEvents(treeId, streamId).size)
        assertNull(reopened.receipt(treeId, OperationId("op-full")))
        assertIs<CommitResult.Committed>(
            reopened.commit(treeId, SessionChange(OperationId("op-after-free"), "da", WriteAuthority.TreeOwner(treeId, rLease.epoch), events = listOf(PendingEvent(streamId, "ok", "{}", null, null, 60L)))),
        )
        assertEquals(3, reopened.loadEvents(treeId, streamId).size)
        rLease.release(); reopened.close()
    }

    @Test
    fun q6_corruptMiddleFramesAndUnsupportedHeadersNeverTruncateFile() = runTest {
        val fs = InMemoryFaultFileStore()
        val store = seedBaseTree(fs, align = false)
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val objBytes = "verified-blob-payload".encodeToByteArray()
        assertIs<CommitResult.Committed>(
            store.commit(
                treeId,
                SessionChange(
                    OperationId("op-2"), "d2", WriteAuthority.TreeOwner(treeId, lease.epoch),
                    events = listOf(PendingEvent(streamId, "e2", "{}", TurnId("t2"), null, 30L)),
                    objects = listOf(PendingObject.Inline(ObjectId("blob-1"), streamId, "text/plain", objBytes)),
                ),
            ),
        )
        lease.release(); store.close()
        val flogPath = FlogPaths.flogPath(root, treeId)
        val golden = fs.rawBytes(flogPath)
        verifyAllCorruptionCasesUntouched(flogPath, golden)

        // Contrast: 137-byte torn EOF tail IS cleanly truncated (Case 1).
        val tornFs = InMemoryFaultFileStore()
        tornFs.setRawBytes(flogPath, golden + ByteArray(137) { 0x42 })
        val tornStore = newStore(tornFs, align = false)
        val tLease = assertIs<AcquireResult.Acquired>(tornStore.acquire(treeId)).lease
        assertEquals(golden.size, tornFs.rawBytes(flogPath).size)
        assertContentEquals(objBytes, tornStore.readObject(treeId, streamId, ObjectId("blob-1")))
        tLease.release(); tornStore.close()
    }

    private fun findFrameOffsetByKind(bytes: ByteArray, kind: Byte): Int {
        var pos = 0
        while (pos < bytes.size) {
            if (pos + 4 <= bytes.size && cc.noharry.agent.store.file.codec.getIntBe(bytes, pos) == FlogWireFormat.MAGIC_PUB) {
                pos += FlogWireFormat.PUB_MARKER_BYTES; continue
            }
            val hdr = (FlogFrameCodec.decodeHeader(bytes, pos) as cc.noharry.agent.store.file.codec.HeaderDecodeResult.Ok).header
            if (hdr.frameKind == kind) return pos
            pos += hdr.frameLen
        }
        error("Frame kind $kind not found.")
    }

    private suspend fun verifyAllCorruptionCasesUntouched(flogPath: String, golden: ByteArray) {
        val h0 = (FlogFrameCodec.decodeHeader(golden, 0) as cc.noharry.agent.store.file.codec.HeaderDecodeResult.Ok).header
        val f1 = h0.frameLen + FlogWireFormat.PUB_MARKER_BYTES
        val fData = findFrameOffsetByKind(golden, FlogWireFormat.FRAME_KIND_DATA)
        val mutations: List<Pair<String, (ByteArray) -> Unit>> = listOf(
            "mid-header" to { b -> b[10] = (b[10].toInt() xor 1).toByte() },
            "mid-payload" to { b -> b[68] = (b[68].toInt() xor 1).toByte() },
            "mid-pub" to { b -> b[h0.frameLen + 6] = (b[h0.frameLen + 6].toInt() xor 1).toByte() },
            "committed-data-chunk" to { b -> b[fData + 72] = (b[fData + 72].toInt() xor 1).toByte() },
            "last-payload" to { b -> b[b.size - 40] = (b[b.size - 40].toInt() xor 1).toByte() },
            "bad-version" to { b -> putShortBe(b, f1 + 4, 2); putIntBe(b, f1 + 60, Crc32c.compute(b, f1, 60)) },
            "bad-codec" to { b -> b[f1 + 7] = 99; putIntBe(b, f1 + 60, Crc32c.compute(b, f1, 60)) },
            "rev-gap" to { b -> putLongBe(b, f1 + 32, 99L); putIntBe(b, f1 + 60, Crc32c.compute(b, f1, 60)) },
        )
        for ((name, mutate) in mutations) {
            val copy = golden.copyOf().also(mutate)
            val testFs = InMemoryFaultFileStore().apply { setRawBytes(flogPath, copy) }
            val s = newStore(testFs, align = false)
            assertIs<AcquireResult.Corrupt>(s.acquire(treeId), "Expected Corrupt for $name")
            assertContentEquals(copy, testFs.rawBytes(flogPath), "File must stay unmodified for $name")
            s.close()
        }
    }

    @Test
    fun q7_and_q10_externalReaderIgnoresUnpublishedTailAndPrepareForBackgroundDrainsLocks() = runTest {
        val fs = InMemoryFaultFileStore()
        val writer = seedBaseTree(fs)
        val lease = assertIs<AcquireResult.Acquired>(writer.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        // Buffered commit (no PUB!) must remain invisible to external BARRIER_SYNC reader.
        assertIs<CommitResult.Committed>(
            writer.commit(treeId, SessionChange(OperationId("unpub"), "du", auth, durability = DurabilityMode.NO_SYNC, events = listOf(PendingEvent(streamId, "unpub", "{}", null, null, 30L)))),
        )
        val externalReader = newStore(fs)
        assertEquals(1, externalReader.loadEvents(treeId, streamId).size)

        // Barrier commit publishes both preceding buffered commit and barrier commit atomically.
        assertIs<CommitResult.Committed>(
            writer.commit(treeId, SessionChange(OperationId("bar"), "db", auth, durability = DurabilityMode.BARRIER_SYNC, events = listOf(PendingEvent(streamId, "bar", "{}", null, null, 31L)))),
        )
        assertEquals(3, externalReader.loadEvents(treeId, streamId).size)
        assertEquals(1, fs.activeLockCount())

        // Q10: prepareForBackground drains active locks cleanly to 0 (0xdead10cc discipline).
        writer.prepareForBackground()
        assertEquals(0, fs.activeLockCount())
        val afterBg = assertIs<AcquireResult.Acquired>(externalReader.acquire(treeId)).lease
        assertNotNull(afterBg)
        afterBg.release()
        externalReader.close()
        writer.close()
    }

    @Test
    fun q7_catalogAtomicWriteFailureNeverBreaksCommitHotPath() = runTest {
        val fs = InMemoryFaultFileStore()
        val store = seedBaseTree(fs)
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        val writesBefore = fs.atomicWriteCount
        fs.interceptor = object : FaultInterceptor {
            override fun beforeAtomicWrite(path: String) {
                throw StorageIoException("Simulated Windows NTFS sharing violation on $path")
            }
        }
        // Commit hot path MUST NOT write catalog.bin at all!
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("hot-1"), "dh", auth, events = listOf(PendingEvent(streamId, "hot", "{}", null, null, 99L)))),
        )
        assertEquals(writesBefore, fs.atomicWriteCount)
        assertEquals(2, store.loadEvents(treeId, streamId).size)
        lease.release()
        store.close()
    }

    @Test
    fun p0_1_coldSkipListRespectsTombstoneAndUnpublishedTail() = runTest {
        val fs = InMemoryFaultFileStore()
        // seedBaseTree writes op-base + releases lease (emitting TAIL_SUMMARY with deleted=false).
        val s1 = seedBaseTree(fs, align = false)
        // (b) Append an unpublished NO_SYNC commit under BARRIER_SYNC, then simulate crash (no PUB!).
        val lease1 = assertIs<AcquireResult.Acquired>(s1.acquire(treeId)).lease
        assertIs<CommitResult.Committed>(
            s1.commit(
                treeId,
                SessionChange(
                    OperationId("unpub-2"), "du2", WriteAuthority.TreeOwner(treeId, lease1.epoch),
                    durability = DurabilityMode.NO_SYNC,
                    events = listOf(PendingEvent(streamId, "unpub.ev", "{\"secret\":1}", null, null, 30L)),
                ),
            ),
        )
        val coldReader = newStore(fs, align = false)
        assertEquals("turn.started", coldReader.readEvent(treeId, streamId, 1L)?.type)
        assertNull(coldReader.readEvent(treeId, streamId, 2L), "Cold readEvent must hide unpublished NO_SYNC frame")

        // (a) Delete the tree (writes tombstone COMMIT pointing back to prior TAIL_SUMMARY).
        assertIs<cc.noharry.agent.store.DeleteTreeResult.Deleted>(
            s1.deleteTree(treeId, WriteAuthority.TreeOwner(treeId, lease1.epoch), 50L),
        )
        assertNull(coldReader.readEvent(treeId, streamId, 1L), "Cold readEvent must reject tombstoned tree even with prior TAIL_SUMMARY")
        coldReader.close(); s1.close()
    }

    @Test
    fun p0_2_zeroFilledEofTrailerRecoversViaCase1InsteadOfCorrupt() = runTest {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs, align = false).close()
        val flogPath = FlogPaths.flogPath(root, treeId)
        val baseBytes = fs.rawBytes(flogPath)
        // Append a valid-header frame whose trailer endMagic is zero-filled at EOF >= lastPublishedPos.
        val fakeCommit = FlogFrameCodec.encodeFrame(
            FlogWireFormat.FRAME_KIND_COMMIT, FlogWireFormat.FLAG_BARRIER,
            cc.noharry.agent.store.file.codec.FlogHashing.treeIdHash16(treeId),
            treeRevision = 2L, ownerEpoch = 1L,
            prevFrameOffset = findFrameOffsetByKind(baseBytes, FlogWireFormat.FRAME_KIND_TAIL_SUMMARY).toLong(),
            payload = ByteArray(32), frameOffset = baseBytes.size.toLong(), alignToSector = false,
        ).bytes
        for (i in fakeCommit.size - FlogWireFormat.FRAME_TRAILER_BYTES until fakeCommit.size) fakeCommit[i] = 0
        fs.setRawBytes(flogPath, baseBytes + fakeCommit)

        // External reader silently ignores torn EOF trailer; owner recovers via Case 1 (truncates, NOT Corrupt).
        val reader = newStore(fs, align = false)
        assertEquals(1, reader.loadEvents(treeId, streamId).size)
        val lease = assertIs<AcquireResult.Acquired>(reader.acquire(treeId)).lease
        assertEquals(baseBytes.size, fs.rawBytes(flogPath).size)
        lease.release(); reader.close()
    }

    @Test
    fun p0_3_partialWriteEnospcFollowedByReleaseLeaseRecoversCleanly() = runTest {
        val fs = InMemoryFaultFileStore()
        seedBaseTree(fs, align = false).close()
        val store = newStore(fs, align = false)
        val lease = assertIs<AcquireResult.Acquired>(store.acquire(treeId)).lease
        val auth = WriteAuthority.TreeOwner(treeId, lease.epoch)
        // Commit 1 succeeds so commitsSinceSummary == 1 (releaseLease would normally append TAIL_SUMMARY!).
        assertIs<CommitResult.Committed>(
            store.commit(treeId, SessionChange(OperationId("ok-1"), "d1", auth, events = listOf(PendingEvent(streamId, "ok", "{}", null, null, 30L)))),
        )
        // Inject partial write + ENOSPC on Commit 2: writes 40 torn bytes before throwing StorageDiskFullException!
        val flogPath = FlogPaths.flogPath(root, treeId)
        fs.interceptor = object : FaultInterceptor {
            override fun beforeAppend(path: String, currentSize: Long, bytes: ByteArray): Int {
                if (path.endsWith(".flog")) {
                    fs.setRawBytes(flogPath, fs.rawBytes(flogPath) + bytes.copyOf(minOf(40, bytes.size)))
                    throw StorageDiskFullException("Partial write + ENOSPC")
                }
                return bytes.size
            }
        }
        assertFailsWith<StorageDiskFullException> {
            store.commit(treeId, SessionChange(OperationId("fail-2"), "d2", auth, events = listOf(PendingEvent(streamId, "bad", "{}", null, null, 40L))))
        }
        fs.interceptor = null
        // releaseLease MUST NOT append TAIL_SUMMARY after torn bytes!
        lease.release(); store.close()

        val reopened = newStore(fs, align = false)
        val rLease = assertIs<AcquireResult.Acquired>(reopened.acquire(treeId)).lease
        assertEquals(2, reopened.loadEvents(treeId, streamId).size)
        rLease.release(); reopened.close()
    }
}
