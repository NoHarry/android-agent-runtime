@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.FactInput
import cc.noharry.agent.InputPart
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LogProjectionHarness
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionJson
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Facts, blobs and the host log (`docs/design/log-as-source-detail.md` 6.1, 6.3, 1.5, 1.6, 1.11) through the thread API:
 * idempotent by key, across a restart too; in a running turn's span, and from inside a tool call after the call's
 * start and before its result, under concurrent turns and appends; redacted; bounded; refused on a store another
 * process writes. On a runtime without storage ([OnMemory]) and on SQLite through JDBC ([OnJdbc]).
 */
abstract class ThreadFactsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    /** Whether the runtime keeps its logs on a storage root, which a later runtime opens again. */
    abstract val stored: Boolean

    private val root: File = Files.createTempDirectory("thread-facts-").toFile()
    private val runtimes = CopyOnWriteArrayList<AgentRuntime>()

    class OnMemory : ThreadFactsTest() {
        override val stored = false
    }

    class OnJdbc : ThreadFactsTest() {
        override val stored = true
    }

    @After
    fun close() = runBlocking {
        runtimes.forEach { it.closeAndJoin() }
        root.deleteRecursively()
        Unit
    }

    private fun build(model: ModelClient = answering(), configure: AgentRuntimeBuilder.() -> AgentRuntimeBuilder = { this }): AgentRuntime {
        val builder = AgentRuntimeBuilder.create().inMemory().model(model).projection(FactLines(), hostStream = true)
        if (stored) builder.storage(File(root, "storage")).storageDriver(JdbcLogStorage.Factory())
        return builder.configure().build().also { runtimes += it }
    }

    @Test
    fun aKeyedFactIsAppendedOnceAndReadBackWithItsBodyAsWritten() = runBlocking {
        val runtime = build()
        val thread = runtime.startThread()
        val body = SessionJson.Object(mapOf("price" to SessionJson.Number("1.50"), "names" to SessionJson.Array(listOf(SessionJson.Text("a")))))
        val first = thread.appendFact(FactInput("plans", "fired", body, key = "fired:p1:9"))
        val again = thread.appendFact(FactInput("plans", "fired", SessionJson.Object(emptyMap()), key = "fired:p1:9"))
        val other = thread.appendFact(FactInput("plans", "missed", body, key = "fired:p1:9"))
        val unkeyed = listOf(thread.appendFact(FactInput("plans", "note", body)), thread.appendFact(FactInput("plans", "note", body)))

        assertEquals("a repeated key appends nothing", first, again)
        assertTrue(other > first && unkeyed[0] > other && unkeyed[1] > unkeyed[0])
        assertEquals(
            listOf(
                "plans/fired/fired:p1:9/{\"price\":1.50,\"names\":[\"a\"]}@$first - [] -",
                "plans/missed/fired:p1:9/{\"price\":1.50,\"names\":[\"a\"]}@$other - [] -",
                "plans/note/null/{\"price\":1.50,\"names\":[\"a\"]}@${unkeyed[0]} - [] -",
                "plans/note/null/{\"price\":1.50,\"names\":[\"a\"]}@${unkeyed[1]} - [] -",
            ),
            thread.read(FactLines()),
        )
        LogProjectionHarness.check(runtime, thread.id, FactLines())
        if (stored) {
            runtime.closeAndJoin()
            val reopened = build().resumeThread(thread.id)
            assertEquals("the key holds across a restart", first, reopened.appendFact(FactInput("plans", "fired", body, key = "fired:p1:9")))
            assertEquals(4, reopened.read(FactLines()).size)
        }
    }

    @Test
    fun aFactAppendedWhileATurnRunsIsInItsSpanAndOneFromItsToolCallNamesTheCall() = runBlocking {
        lateinit var thread: AgentThread
        lateinit var runtime: AgentRuntime
        val car = Car("open_window" to { _ ->
            thread.appendFact(FactInput("car", "opened", fields("window" to 1), key = "opened"))
            runtime.hostLog.appendFact(FactInput("car", "opened", fields("thread" to thread.id)))
            """{"ok":true}"""
        })
        val model = RecordingModel { index, _ ->
            if (index == 0) {
                thread.appendFact(FactInput("voice", "heard", fields("text" to "open it")))
                emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
            } else emitAll(finish("Opened."), ModelEvent.Completed)
        }
        runtime = build(model) { tools(car) }
        thread = runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("open the window").status)

        val records = log(runtime, thread.id).all()
        val span = records.single { it.recordType == RecordType.RUN_STARTED }.span
        val heard = records.single { it.recordType == RecordType.FACT && (it.payload() as FactRecord).kind == "heard" }
        val opened = records.single { it.recordType == RecordType.FACT && (it.payload() as FactRecord).kind == "opened" }
        val started = records.single { (it.payload() as? ToolStartedRecord)?.name == "mcp__car__open_window" }
        val result = records.single { (it.payload() as? ToolResultRecord)?.name == "mcp__car__open_window" }
        assertEquals("a fact of a running turn is in its span", span, heard.span)
        assertEquals(span, opened.span)
        assertTrue("after the call's start and before its result", started.seq < opened.seq && opened.seq < result.seq)
        assertEquals(listOf(started.seq), opened.cause)
        val call = (started.payload() as ToolStartedRecord).callId
        assertEquals(thread.id to call, (opened.payload() as FactRecord).about?.let { it.thread to it.callId })
        val host = runtime.hostLog.events().single { it.recordType == "fact" }
        assertEquals("a fact of the call in another log names its thread, turn and span", thread.id, (host.obj("about")?.values?.get("thread") as SessionJson.Text).value)
        assertEquals(call, (host.obj("about")?.values?.get("callId") as SessionJson.Text).value)
        assertEquals(span, (host.obj("about")?.values?.get("span") as SessionJson.Text).value)
        assertNull("a host stream record has no span", host.spanId)
        LogProjectionHarness.check(runtime, thread.id, FactLines())
        LogProjectionHarness.check(runtime, null, FactLines())
    }

    @Test
    fun underConcurrentTurnsAndAppendsEveryToolsFactPrecedesItsResultAndKeysStayUnique() = runBlocking {
        val threads = HashMap<String, AgentThread>()
        lateinit var runtime: AgentRuntime
        val car = Car("open_window" to { arguments ->
            val name = arguments.substringAfter("\"thread\":\"").substringBefore('"')
            val call = arguments.substringAfter("\"call\":\"").substringBefore('"')
            delay(5)
            synchronized(threads) { threads.getValue(name) }.appendFact(FactInput("car", "opened", fields("call" to call), key = "opened:$call"))
            runtime.hostLog.appendFact(FactInput("car", "opened", fields("call" to call), key = "$name:$call"))
            """{"ok":true}"""
        })
        val model = RecordingModel { index, request ->
            val name = request.messages.first { it.role == "user" }.content.substringBefore(' ')
            if (request.messages.last().role == "user") emitAll(
                ModelEvent.ToolCall("a$index", "mcp__car__open_window", """{"thread":"$name","call":"a$index"}"""),
                ModelEvent.ToolCall("b$index", "mcp__car__open_window", """{"thread":"$name","call":"b$index"}"""),
                ModelEvent.Completed,
            ) else emitAll(finish("Done."), ModelEvent.Completed)
        }
        runtime = build(model) { tools(car) }
        listOf("x", "y", "z").forEach { name -> threads[name] = runtime.startThread(ThreadOptions(threadId = name)) }
        val turns = threads.values.map { thread -> async(Dispatchers.IO) { repeat(3) { n -> thread.run("${thread.id} turn $n") } } }
        val appends = threads.values.map { thread ->
            async(Dispatchers.IO) { repeat(30) { n -> thread.appendFact(FactInput("host", "tick", fields("n" to n), key = "tick:${n % 10}")) } }
        }
        (turns + appends).awaitAll()

        for (thread in threads.values) {
            val records = log(runtime, thread.id).all()
            assertEquals("${thread.id}: seqs from 0", records.indices.map { it.toLong() }, records.map { it.seq })
            val starts = records.mapNotNull { r -> (r.payload() as? ToolStartedRecord)?.takeIf { it.name.endsWith("open_window") }?.let { it.callId to r.seq } }.toMap()
            val results = records.mapNotNull { r -> (r.payload() as? ToolResultRecord)?.let { it.callId to r.seq } }.toMap()
            val facts = records.filter { it.recordType == RecordType.FACT }.map { it to (it.payload() as FactRecord) }
            val opened = facts.filter { it.second.ns == "car" }
            assertEquals("${thread.id}: one fact per call", starts.keys, opened.map { it.second.about?.callId }.toSet())
            opened.forEach { (record, fact) ->
                val call = checkNotNull(fact.about?.callId)
                assertEquals("${thread.id} $call: caused by its start", listOf(starts.getValue(call)), record.cause)
                assertTrue("${thread.id} $call: before its result", record.seq < results.getValue(call))
            }
            assertEquals("${thread.id}: ten keys, each once", 10, facts.count { it.second.ns == "host" })
        }
        assertEquals("the host log has each call's fact once", 18, runtime.hostLog.events().count { it.recordType == "fact" })
        threads.keys.forEach { LogProjectionHarness.check(runtime, it, FactLines()) }
        LogProjectionHarness.check(runtime, null, FactLines())
    }

    @Test
    fun aFactsCredentialsAreRedactedAndItsKeyStillHolds() = runBlocking {
        val runtime = build { redact { listOf(SECRET) } }
        val thread = runtime.startThread()
        val body = fields("token" to SECRET, "json" to """{"k":"$SECRET"}""", SECRET to "as a key")
        val first = thread.appendFact(FactInput("auth", "login", body, key = "login:$SECRET"))
        assertEquals(first, thread.appendFact(FactInput("auth", "login", body, key = "login:$SECRET")))
        thread.appendFact(FactInput("net", "transport", fields("line" to "Authorization: Bearer abcdef0123456789xyz")))
        val stored = log(runtime, thread.id).all().filter { it.recordType == RecordType.FACT }.joinToString("\n") { it.data.toString() }
        assertFalse(stored, stored.contains(SECRET))
        assertFalse("a transport fact's credential pattern is redacted: $stored", stored.contains("abcdef0123456789xyz"))
        assertTrue(stored, stored.contains("[redacted]"))
        assertEquals(2, thread.read(FactLines()).size)
    }

    @Test
    fun aFactIsBoundedAndNamed() = runBlocking {
        val thread = build().startThread()
        assertThrows(IllegalArgumentException::class.java) { FactInput("Plans", "fired", fields()) }
        assertThrows(IllegalArgumentException::class.java) { FactInput("runtime", "fired", fields()) }
        assertThrows(IllegalArgumentException::class.java) { FactInput("plans", "Fired", fields()) }
        assertThrows(IllegalArgumentException::class.java) { FactInput("plans", "fired", fields(), key = "k".repeat(129)) }
        val large = fields("text" to "x".repeat(64 * 1024))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { thread.appendFact(FactInput("plans", "fired", large)) } }
        val number = SessionJson.Object(mapOf("n" to SessionJson.Number("NaN")))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { thread.appendFact(FactInput("plans", "fired", number)) } }
        assertEquals(emptyList<String>(), thread.read(FactLines()))
    }

    @Test
    fun aBlobIsKeptByHashReadBackAndServesAsAnAttachment() = runBlocking {
        val model = RecordingModel { _, _ -> emitAll(finish("Read."), ModelEvent.Completed) }
        val runtime = build(model) { redact { listOf(SECRET) } }
        val thread = runtime.startThread()
        val picture = byteArrayOf(1, 2, 3, 4)
        val ref = thread.putBlob(picture, "image/png")
        assertEquals(sha256(picture) to 4L, ref.sha256 to ref.byteSize)
        assertArrayEquals(picture, thread.readBlob(ref.sha256))
        val note = thread.putBlob("the key is $SECRET".toByteArray(), "text/plain")
        assertEquals("a text blob is kept redacted", "the key is [redacted]", String(checkNotNull(thread.readBlob(note.sha256))))
        thread.run(TurnInput.of(InputPart.Text("Read this."), InputPart.Attachment(note)))
        assertTrue(model.sent.single().messages.any { it.content.contains("the key is [redacted]") })
        val hostRef = runtime.hostLog.putBlob(picture, "image/png")
        assertArrayEquals(picture, runtime.hostLog.readBlob(hostRef.sha256))
        assertNull("a thread holds only its own blobs", runtime.startThread().readBlob(ref.sha256))
        if (stored) {
            runtime.closeAndJoin()
            val reopened = build(model)
            assertArrayEquals(picture, reopened.resumeThread(thread.id).readBlob(ref.sha256))
            assertArrayEquals(picture, reopened.hostLog.readBlob(hostRef.sha256))
        }
    }

    @Test
    fun theHostLogListsAndTellsItsRecords() = runBlocking {
        val runtime = build()
        val heard = CopyOnWriteArrayList<SessionEvent>()
        runtime.hostLog.subscribe { heard += it }.use {
            val first = runtime.hostLog.appendFact(FactInput("plans", "book", fields("op" to "CREATE")))
            val second = runtime.hostLog.appendFact(FactInput("plans", "fired", fields("plan" to "p1"), key = "fired:p1"))
            assertEquals(second, runtime.hostLog.appendFact(FactInput("plans", "fired", fields(), key = "fired:p1")))
            val listed = runtime.hostLog.events(afterSeq = first - 1)
            assertEquals(listOf(first, second), listed.map { it.seq })
            assertEquals(listOf("fact", "fact"), listed.map { it.recordType })
            assertEquals(listOf(first), runtime.hostLog.events(afterSeq = first - 1, limit = 1).map { it.seq })
            assertEquals("host.created", runtime.hostLog.events(limit = 1).single().recordType)
            assertTrue(runtime.hostLog.events(afterSeq = Long.MAX_VALUE).isEmpty())
            eventually(5_000) { heard.size >= 2 }
            assertEquals(listOf(first, second), heard.map { it.seq })
        }
        assertEquals(2, runtime.hostLog.read(FactLines()).size)
        LogProjectionHarness.check(runtime, null, FactLines())
    }

    @Test
    fun whereAnotherProcessWritesTheStoreFactsAndBlobsAreRefusedAndReadsGoOn() = runBlocking {
        assumeTrue(stored)
        val runtime = build()
        val thread = runtime.startThread()
        thread.appendFact(FactInput("plans", "fired", fields("plan" to "p1")))
        runtime.closeAndJoin()
        ThreadLogs(File(root, "storage").canonicalFile, JdbcLogStorage.Factory()).use { writer ->
            writer.host()
            val reader = build()
            val resumed = reader.resumeThread(thread.id)
            assertEquals(1, resumed.read(FactLines()).size)
            assertEquals(0, reader.hostLog.read(FactLines()).size)
            for (write in listOf<suspend () -> Unit>(
                { resumed.appendFact(FactInput("plans", "fired", fields())) },
                { resumed.putBlob(byteArrayOf(1), "image/png") },
                { reader.hostLog.appendFact(FactInput("plans", "fired", fields())) },
            )) {
                val failure = assertThrows(IllegalStateException::class.java) { runBlocking { write() } }
                assertTrue(failure.message, failure.message!!.startsWith(LogErrorCodes.LOG_LOCKED))
            }
            reader.closeAndJoin()
        }
    }

    private fun log(runtime: AgentRuntime, threadId: String): ThreadLog =
        checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(threadId))

    private fun answering() = RecordingModel { index, _ -> emitAll(finish("Noted $index."), ModelEvent.Completed) }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val SECRET = "sk-test-0123456789abcdef"

        fun fields(vararg pairs: Pair<String, Any>): SessionJson.Object = SessionJson.Object(
            pairs.associate { (key, value) ->
                key to when (value) {
                    is Int -> SessionJson.Number(value.toString())
                    else -> SessionJson.Text(value.toString())
                }
            },
        )
    }
}
