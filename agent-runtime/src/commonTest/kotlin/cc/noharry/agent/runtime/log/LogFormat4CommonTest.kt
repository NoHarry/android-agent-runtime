package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.projections.ProjectedBodyCache
import cc.noharry.agent.runtime.log.projections.ProjectedMessage
import cc.noharry.agent.runtime.log.projections.ProjectedText
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.LogCatalog
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Multiplatform (JVM + iOS) tests for Format 4 record codecs, folding context, catalogue rendering, and LRU cache. */
class LogFormat4CommonTest {
    @Test
    fun formatVersionAndFoldingThresholdsMatchFormat4() {
        assertEquals(4, LOG_FORMAT_VERSION)
        assertEquals(4096, BLOB_STRING_BYTES)
        assertEquals(1024 * 1024, MAX_RECORD_BYTES)
        assertEquals(16 * 1024 * 1024, MAX_BLOB_BYTES)
    }

    @Test
    fun longStringsFoldsStringsAbove4096Utf8BytesIntoExplicitFoldContext() {
        val exact = "a".repeat(4096)
        val over = "a".repeat(4097)
        val multiByteOver = "中".repeat(1366) // 1366 * 3 = 4098 UTF-8 bytes
        val ctx = BlobFoldContext()

        assertNull(LongStrings.moveIfLarge(exact, ctx))
        assertTrue(ctx.isEmpty)

        val payload = JsonObject(
            mapOf("exact" to JsonPrimitive(exact), "over" to JsonPrimitive(over), "utf8" to JsonPrimitive(multiByteOver)),
        )
        val extracted = LongStrings.extract(payload, ctx)
        assertEquals(JsonPrimitive(exact), extracted["exact"])
        assertTrue(BlobRefs.isReference(extracted["over"] as JsonObject))
        assertTrue(BlobRefs.isReference(extracted["utf8"] as JsonObject))
        assertEquals(2, ctx.blobs.size)

        val blobs = BlobSource { ctx.copyOf(it) }
        assertEquals(payload, BlobRefs.resolveAll(extracted, blobs))
    }

    @Test
    fun commonRecordCodecsAndLogCatalogRenderWorkInCommonMain() {
        val created = ThreadCreatedRecord("t1", 100L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))
        assertEquals(created, ThreadCreatedRecord.decode(ThreadCreatedRecord.encode(created)))

        val toolResult = ToolResultRecord("c1", "read_file", "ok", ok = true, durationMs = 5L)
        assertEquals(toolResult, ToolResultRecord.decode(ToolResultRecord.encode(toolResult)))

        val msg = MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Inline("hello"), toolCallId = "c1", toolName = "read_file"))
        assertEquals(msg, MessageRecord.decode(MessageRecord.encode(msg)))

        val request = ModelRequest(messages = listOf(ModelMessage("user", "hi")), system = "sys")
        val digest = ModelRequestCodec.digest(request)
        assertTrue(digest.startsWith(ModelRequestCodec.DIGEST_PREFIX))
        assertTrue(isSha256Hex(digest.removePrefix(ModelRequestCodec.DIGEST_PREFIX)))

        val catalog = LogCatalog.render(
            formatVersion = LOG_FORMAT_VERSION,
            codecs = listOf(ThreadCreatedRecord, ToolResultRecord, MessageRecord),
            schemaLines = listOf("user_version 2"),
        )
        assertTrue("format 4\n" in catalog)
        assertTrue("\nthread.created\n" in catalog)
        assertTrue("\ntool.result\n" in catalog)
        assertTrue("\nmessage\n" in catalog)
        assertTrue("\nschema\n  user_version 2\n" in catalog)
    }

    @Test
    fun projectedBodyCacheBatchPrefetchesAndEvictsLruWithinByteBudget() {
        val (refs, source) = sampleCacheFixture()
        val cache = ProjectedBodyCache(maxBytes = 900)
        assertTrue(cache.prefetch(listOf(refs.a, refs.b, refs.a), source).isEmpty())
        assertEquals(1, source.batchCalls)
        assertEquals(0, source.singleCalls)
        assertEquals(800, cache.currentBytes)
        assertEquals(refs.textA, cache.resolve(refs.a, source))
        assertEquals(refs.textB, cache.resolve(refs.b, source))

        // Touch A so B is LRU, then prefetch C -> evicts B.
        assertEquals(refs.textA, cache.resolve(refs.a, source))
        cache.prefetch(listOf(refs.c), source)
        assertEquals(2, source.batchCalls)
        assertEquals(1L, cache.evictions)
        assertEquals(refs.textA, cache.resolve(refs.a, source))
        assertEquals(refs.textC, cache.resolve(refs.c, source))

        // Oversized entry returns via overflow without evicting cached entries.
        val overflow = cache.prefetch(listOf(refs.huge), source)
        assertEquals(refs.textHuge, cache.resolve(refs.huge, source, overflow))
        assertEquals(800, cache.currentBytes)
        assertEquals(1L, cache.evictions)
        assertEquals(0, source.singleCalls)

        val projected = ProjectedMessage("tool", refs.a, toolCallId = "c1", toolName = "read")
        assertEquals(projected, ProjectedMessage.decode(ProjectedMessage.encode(projected)))
        assertFalse(ProjectedMessage.encode(projected).toString().contains("AAAA"))
    }

    @Test
    fun threadExportCodecRoundTripsManifestAndRecordLines() {
        val record = LogRecord(
            seq = 0L,
            at = 1234L,
            type = RecordType.THREAD_CREATED.wireName,
            data = JsonObject(mapOf("id" to JsonPrimitive("t1"))),
        )
        val line = ThreadExportCodec.encodeRecordLine(record)
        val (decodedRecord, recordError) = ThreadExportCodec.decodeRecordLine(line)
        assertNull(recordError)
        assertEquals(record, decodedRecord)

        val sha = sha256Hex("blob".encodeToByteArray())
        val manifest = ThreadExportManifest(
            formatVersion = LOG_FORMAT_VERSION,
            threadId = "t1",
            cutoffSeq = 0L,
            recordCount = 1L,
            recordsSha256 = sha256Hex((line + "\n").encodeToByteArray()),
            blobs = listOf(ThreadExportBlobEntry(sha, 4L)),
        )
        val (decodedManifest, errors) = ThreadExportCodec.decodeManifest(ThreadExportCodec.encodeManifest(manifest))
        assertTrue(errors.isEmpty())
        assertNotNull(decodedManifest)
        assertEquals(manifest, decodedManifest)
    }

    private class SampleRefs(
        val textA: String,
        val textB: String,
        val textC: String,
        val textHuge: String,
        val a: ProjectedText.BlobRef,
        val b: ProjectedText.BlobRef,
        val c: ProjectedText.BlobRef,
        val huge: ProjectedText.BlobRef,
    )

    private class CountingSource(private val bytesBySha: Map<String, ByteArray>) : BlobSource {
        var batchCalls = 0
        var singleCalls = 0

        override fun blob(sha256: String): ByteArray? {
            singleCalls++
            return bytesBySha[sha256]
        }

        override fun readBatch(sha256s: Collection<String>): Map<String, ByteArray> {
            batchCalls++
            return sha256s.mapNotNull { sha -> bytesBySha[sha]?.let { sha to it } }.toMap()
        }
    }

    private fun sampleCacheFixture(): Pair<SampleRefs, CountingSource> {
        val textA = "A".repeat(400)
        val textB = "B".repeat(400)
        val textC = "C".repeat(400)
        val textHuge = "H".repeat(2000)
        val bytesBySha = listOf(textA, textB, textC, textHuge).associate { text ->
            val raw = text.encodeToByteArray()
            sha256Hex(raw) to raw
        }
        fun refOf(text: String) = ProjectedText.BlobRef(sha256Hex(text.encodeToByteArray()), text.encodeToByteArray().size)
        return SampleRefs(textA, textB, textC, textHuge, refOf(textA), refOf(textB), refOf(textC), refOf(textHuge)) to
            CountingSource(bytesBySha)
    }
}
