package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobRefs
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Automatically externalised strings must be readable by reducers before their record commits. */
internal abstract class LongStringFoldTest {
    abstract val driver: StoreDriver
    private val fixture by lazy { LogFixture(driver, LogFixture.QUICK.copy(lingerMillis = 60_000), registered = { listOf(Texts) }) }
    @After fun close() = fixture.close()

    @Test fun aLongFactFoldsLiveAndAfterReopen() {
        val log = fixture.create()
        val text = "large fact ".repeat(5_000)
        log.append(RecordType.FACT, obj("text" to text))
        assertEquals(listOf(text), log.read(Texts) { it })
        log.flushNow()
        val again = fixture.reopen().open(LogFixture.THREAD)!!
        assertEquals(listOf(text), again.read(Texts) { it })
        ProjectionTestHarness.check(again, Texts)
    }

    @Test fun aFailedFoldRemovesOnlyTheBlobsThisRecordStaged() {
        val log = fixture.create()
        val retained = "retained ".repeat(5_000).toByteArray()
        val original = log.putBlob(retained, "text/plain")
        val rejected = "rejected ".repeat(5_000)
        val rejectedHash = sha256Hex(rejected.toByteArray())
        val failure = assertThrows(LogFailedException::class.java) {
            log.append(RecordType.FACT, obj("existing" to String(retained), "text" to rejected, "reject" to true))
        }
        assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
        assertNull("the rejected record published no blob", log.readBlob(rejectedHash))
        assertArrayEquals("a pre-existing pending blob is untouched", retained, log.readBlob(original))
        assertEquals(0L, log.lastSeq)
    }

    @Test fun aFailedCommitLeavesNoBlobAndRetryCanPublishItAgain() {
        val log = fixture.create()
        val text = "retry text ".repeat(5_000)
        val sha = sha256Hex(text.toByteArray())
        val failOnce = AtomicBoolean(true)
        fixture.faults.hook = { table, _ -> if (table == "records" && failOnce.getAndSet(false)) error("injected commit failure") }
        log.append(RecordType.FACT, obj("text" to text))
        assertThrows(LogFailedException::class.java) { log.flushNow() }
        assertNull(log.readBlob(sha))
        fixture.faults.hook = { _, _ -> }
        log.append(RecordType.FACT, obj("text" to text))
        log.flushNow()
        // A later reference needs no new bytes: the successful retry cleared the lost-blob marker.
        log.append(RecordType.FACT, obj("text" to obj("\$blob" to sha, "n" to text.toByteArray().size)))
        log.flushNow()
        assertEquals(listOf(text, text), log.read(Texts) { it })
        assertEquals(listOf(text, text), fixture.reopen().open(LogFixture.THREAD)!!.read(Texts) { it })
    }

    private object Texts : Projection<List<String>> {
        override val id = "long-texts"
        override val version = 1
        override fun initial(): List<String> = emptyList()
        override fun apply(state: List<String>, record: LogRecord, ctx: FoldContext): List<String> {
            if (record.recordType != RecordType.FACT) return state
            val resolved = BlobRefs.resolveAll(record.data) { ctx.blob(it) } as JsonObject
            if (resolved["reject"]?.jsonPrimitive?.booleanOrNull == true) error("injected reducer failure")
            return state + resolved.getValue("text").jsonPrimitive.content
        }
        override fun encode(state: List<String>): JsonElement = JsonArray(state.map(::JsonPrimitive))
        override fun decode(json: JsonElement): List<String> = json.jsonArray.map { it.jsonPrimitive.content }
    }
}
