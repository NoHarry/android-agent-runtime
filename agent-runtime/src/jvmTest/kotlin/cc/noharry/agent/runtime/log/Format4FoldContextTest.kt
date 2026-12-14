package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.LogSchema
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Format 4 constants, 4096-byte string folding threshold into CAS storage, zero ThreadLocal fields on
 * [ThreadLog] and [LogCodec], and concurrent multi-thread folding isolation with explicit [BlobFoldContext].
 */
class Format4FoldContextTest {
    @Test
    fun logCodecIsFormat4AndUsesZeroThreadLocals() {
        assertEquals(4, LogCodec.FORMAT_VERSION)
        assertEquals(4096, BLOB_STRING_BYTES)
        assertEquals(16 * 1024 * 1024, MAX_BLOB_BYTES)
        assertEquals(1024 * 1024, MAX_RECORD_BYTES)

        val threadLogThreadLocals = ThreadLog::class.java.declaredFields.filter { ThreadLocal::class.java.isAssignableFrom(it.type) }
        assertTrue("ThreadLog must not declare ThreadLocal fields: $threadLogThreadLocals", threadLogThreadLocals.isEmpty())

        val logCodecThreadLocals = LogCodec::class.java.declaredFields.filter { ThreadLocal::class.java.isAssignableFrom(it.type) }
        assertTrue("LogCodec must not declare ThreadLocal fields: $logCodecThreadLocals", logCodecThreadLocals.isEmpty())
    }

    @Test
    fun stringsAbove4096BytesAndPutBlobsPersistInCasStore() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val log = fixture.logs.create(
                "t-cas",
                ThreadCreatedRecord("t-cas", 1L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val atThreshold = "a".repeat(4096)
            val overThreshold = "b".repeat(4097)
            val inlineRec = log.append(ToolResultRecord("c1", "echo", atThreshold, ok = true, durationMs = 1))
            val foldedRec = log.append(ToolResultRecord("c2", "echo", overThreshold, ok = true, durationMs = 1))
            val binary = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            val binarySha = log.putBlob(binary, "image/png")
            log.flushNow()

            assertTrue("4096-byte string remains inline", inlineRec.data["content"] is JsonPrimitive)
            val blobObj = foldedRec.data["content"] as JsonObject
            assertTrue("4097-byte string folds into \$blob", BlobRefs.isReference(blobObj))
            val foldedSha = (blobObj[LongStrings.BLOB_KEY] as JsonPrimitive).content

            val blobsDir = File(fixture.root, LogSchema.BLOBS_DIR)
            assertTrue(File(File(blobsDir, foldedSha.substring(0, 2)), foldedSha).isFile)
            assertTrue(File(File(blobsDir, binarySha.substring(0, 2)), binarySha).isFile)

            val reopened = fixture.reopen().open("t-cas")!!
            assertEquals(atThreshold, (reopened.all()[1].payload(reopened.blobSource) as ToolResultRecord).content)
            assertEquals(overThreshold, (reopened.all()[2].payload(reopened.blobSource) as ToolResultRecord).content)
            assertArrayEquals(binary, reopened.readBlob(binarySha))
        }
    }

    @Test
    fun concurrentThreadsFoldSimultaneouslyWithZeroCrossThreadBleed() {
        val threadCount = 8
        val recordsPerThread = 12
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(BodyCollector) }).use { fixture ->
            val logs = (0 until threadCount).map { idx ->
                val id = "concurrent-$idx"
                fixture.logs.create(
                    id,
                    ThreadCreatedRecord(id, 1L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
                )
            }
            val startGate = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threadCount)
            try {
                val tasks = logs.mapIndexed { threadIdx, log ->
                    Callable {
                        startGate.await()
                        val expected = ArrayList<String>(recordsPerThread)
                        repeat(recordsPerThread) { step ->
                            val body = "thread=$threadIdx;step=$step;" + ('a' + (threadIdx % 26)).toString().repeat(4500 + step * 37)
                            expected += body
                            val rec = log.append(FactRecord("concurrent", "blob", body = obj("payload" to body)))
                            assertTrue(BlobRefs.containsReference(rec.data))
                        }
                        log.flushNow()
                        assertEquals(expected, log.read(BodyCollector) { it })
                        expected
                    }
                }
                val futures = tasks.map { pool.submit(it) }
                startGate.countDown()
                val expectedByThread = futures.map { it.get() }

                val reopenedStore = fixture.reopen()
                expectedByThread.forEachIndexed { threadIdx, expected ->
                    val reopened = reopenedStore.open("concurrent-$threadIdx")!!
                    assertEquals(expected, reopened.read(BodyCollector) { it })
                    val allPayloads = reopened.all(from = 1).map {
                        (it.payload(reopened.blobSource) as FactRecord).body["payload"]!!.jsonPrimitive.content
                    }
                    assertEquals(expected, allPayloads)
                    assertFalse(allPayloads.any { !it.startsWith("thread=$threadIdx;") })
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private object BodyCollector : Projection<List<String>> {
        override val id = "body-collector"
        override val version = 1
        override fun initial(): List<String> = emptyList()
        override fun apply(state: List<String>, record: LogRecord, ctx: FoldContext): List<String> {
            if (record.recordType != RecordType.FACT) return state
            val resolved = BlobRefs.resolveAll(record.data) { ctx.blob(it) } as JsonObject
            val body = resolved.getValue("body") as JsonObject
            return state + body.getValue("payload").jsonPrimitive.content
        }
        override fun encode(state: List<String>): JsonElement = JsonArray(state.map(::JsonPrimitive))
        override fun decode(json: JsonElement): List<String> = json.jsonArray.map { it.jsonPrimitive.content }
    }
}
