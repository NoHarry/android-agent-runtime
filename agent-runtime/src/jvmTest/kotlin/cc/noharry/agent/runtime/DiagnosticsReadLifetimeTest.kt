@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.MEMORY_THREADS
import cc.noharry.agent.spi.SessionEventQuery
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

/** Public diagnostics own their entire cold read, including the cursors opened after folding has finished. */
class DiagnosticsReadLifetimeTest {
    @Test fun queryCompletesBeforeConcurrentDeletion() = runBlocking { deleting(Read.QUERY, shared = false) }
    @Test fun replayCompletesBeforeAnotherFacadeDeletesTheThread() = runBlocking { deleting(Read.REPLAY, shared = true) }

    @Test fun closeAndJoinWaitsForAnAcceptedColdQueryToMaterialize() = runBlocking {
        val fixture = fixture(Read.QUERY)
        val gate = RecordGate(fixture.thread)
        val reader = store(fixture.root, gate)
        try {
            coroutineScope {
                val reading = async(Dispatchers.IO) { Read.QUERY.read(reader.diagnostics, fixture.thread) }
                try {
                    gate.awaitEntered()
                    val closing = async(Dispatchers.IO) { reader.closeAndJoin(); true }
                    assertNull("closeAndJoin released the store during an accepted query", withTimeoutOrNull(200) { closing.await() })
                    gate.release.countDown()
                    assertEquals(fixture.expected, reading.await())
                    assertTrue(withTimeout(5_000) { closing.await() })
                } finally { gate.release.countDown() }
            }
        } finally { gate.release.countDown(); reader.closeAndJoin(); fixture.root.deleteRecursively() }
    }

    @Test fun coldReadsArePinnedAgainstRootlessRetentionWithoutBlockingOtherThreads() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().buildStore() as DefaultThreadRuntime
        val gate = ColdGate("held")
        gate.enabled = false
        try {
            runtime.startThread(ThreadOptions(threadId = "held")).record(RecordedTurn("question", "reply", "fixture", turnId = "one"))
            val expected = runtime.diagnostics.replaySessionEvents("held", "one")
            repeat(MEMORY_THREADS - 1) { runtime.startThread(ThreadOptions(threadId = "old-$it")) }
            runtime.logs.logs.register(gate, threads = true, hostStream = false).use {
                // Force the existing memory log through the same cold-load path as a reopened durable log.
                val log = checkNotNull(runtime.logs.logs.open("held"))
                log.lock.lock()
                try { log.loaded = null } finally { log.lock.unlock() }
                gate.enabled = true
                coroutineScope {
                    val reading = async(Dispatchers.IO) { runtime.diagnostics.replaySessionEvents("held", "one") }
                    try {
                        gate.awaitEntered()
                        val pressure = async(Dispatchers.IO) {
                            repeat(4) { runtime.startThread(ThreadOptions(threadId = "new-$it")) }
                        }
                        withTimeout(2_000) { pressure.await() }
                        assertTrue("an accepted read must stay pinned", "held" in runtime.logs.logs.threads())
                        assertEquals(MEMORY_THREADS, runtime.logs.logs.threads().size)
                        gate.release.countDown()
                        assertEquals(expected, reading.await())
                    } finally { gate.release.countDown() }
                }
            }
        } finally { gate.release.countDown(); runtime.closeAndJoin() }
    }

    @Test fun pinAdmissionDoesNotHoldCoordinationWhileRetentionRunsAColdHostReducer() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().buildStore() as DefaultThreadRuntime
        val gate = CoordinatingGate { runtime.isCurrent("coordination-control", 0) }
        try {
            runtime.startThread(ThreadOptions(threadId = "cold")).record(RecordedTurn("q", "a", "fixture", turnId = "two"))
            repeat(MEMORY_THREADS - 2) { runtime.startThread(ThreadOptions(threadId = "idle-$it")) }
            // This read has not acquired its pin yet; use the newest log so this pressure round retains it anyway.
            runtime.startThread(ThreadOptions(threadId = "held")).record(RecordedTurn("q", "a", "fixture", turnId = "one"))
            val expected = runtime.diagnostics.replaySessionEvents("held", "one")
            val cold = checkNotNull(runtime.logs.logs.open("cold"))
            runtime.logs.logs.register(gate).use {
                cold.lock.lock()
                try { cold.loaded = null } finally { cold.lock.unlock() }
                gate.enabled = true
                coroutineScope {
                    // Retention now folds an unpinned cold log while holding the retention monitor.
                    val pressure = async(Dispatchers.IO) { runtime.startThread(ThreadOptions(threadId = "new")) }
                    gate.awaitEntered()
                    val worker = AtomicReference<Thread>()
                    val reading = async(Dispatchers.IO) {
                        worker.set(Thread.currentThread())
                        runtime.diagnostics.replaySessionEvents("held", "one")
                    }
                    try {
                        awaitPinWait(worker)
                        gate.release.countDown()
                        withTimeout(5_000) { pressure.await() }
                        assertTrue("a host reducer must be able to enter coordination while admission waits to pin", gate.coordinated)
                        assertEquals(expected, reading.await())
                    } finally { gate.release.countDown() }
                }
            }
        } finally { gate.release.countDown(); runtime.closeAndJoin() }
    }

    private suspend fun awaitPinWait(worker: AtomicReference<Thread>) = withTimeout(5_000) {
        while (worker.get()?.let { thread ->
            thread.state == Thread.State.BLOCKED && thread.stackTrace.any { it.className.endsWith("MemoryRetention") && it.methodName == "pin" }
        } != true) kotlinx.coroutines.delay(1)
    }

    private suspend fun deleting(read: Read, shared: Boolean) {
        val fixture = fixture(read)
        val gate = RecordGate(fixture.thread)
        val reader = store(fixture.root, gate)
        val deleter = if (shared) store(fixture.root) else reader
        try {
            coroutineScope {
                val reading = async(Dispatchers.IO) { read.read(reader.diagnostics, fixture.thread) }
                try {
                    gate.awaitEntered()
                    val deleting = async(Dispatchers.IO) { deleter.deleteThread(fixture.thread); true }
                    withTimeout(5_000) {
                        while (!(deleter as DefaultThreadRuntime).coordination.slot(fixture.thread).deleting) kotlinx.coroutines.yield()
                    }
                    assertNull("delete finished before the accepted read materialized", withTimeoutOrNull(200) { deleting.await() })
                    // A later read must see absence immediately, rather than joining the deletion drain itself.
                    assertTrue(withTimeout(2_000) { read.read(reader.diagnostics, fixture.thread) }.isEmpty())
                    assertTrue(withTimeout(2_000) { reader.diagnostics.querySessionEvents(SessionEventQuery("other")) }.isNotEmpty())
                    gate.release.countDown()
                    assertEquals(fixture.expected, reading.await())
                    assertTrue(withTimeout(5_000) { deleting.await() })
                    assertFalse(reader.diagnostics.logStatus(fixture.thread).exists)
                } finally { gate.release.countDown() }
            }
        } finally {
            gate.release.countDown()
            if (deleter !== reader) deleter.closeAndJoin()
            reader.closeAndJoin()
            fixture.root.deleteRecursively()
        }
    }

    private suspend fun fixture(read: Read): Fixture {
        val root = threadRoot()
        val id = "held"
        val writer = store(root)
        val expected = try {
            val thread = writer.startThread(ThreadOptions(threadId = id))
            thread.record(RecordedTurn("question " + "q".repeat(40_000), "reply " + "a".repeat(40_000), "fixture", turnId = "one"))
            // The loader retains only two spans in its tail, so replay of the first must open a durable cursor.
            repeat(2) { thread.record(RecordedTurn("later-$it", "reply-$it", "fixture", turnId = "later-$it")) }
            writer.startThread(ThreadOptions(threadId = "other")).record(RecordedTurn("q", "a", "fixture", turnId = "other-turn"))
            read.read(writer.diagnostics, id).also { assertTrue("the full-result oracle must be nonempty", it.isNotEmpty()) }
        } finally { writer.closeAndJoin() }
        return Fixture(root, id, expected)
    }

    private fun store(root: File, gate: RecordGate? = null): AgentRuntime {
        val builder = AgentRuntimeBuilder.create().inMemory().storage(File(root, "storage"))
            .storageDriver(if (gate == null) JdbcLogStorage.Factory() else GatedFactory(gate))
        val built = builder.buildStore()
        if (gate != null) (built as DefaultThreadRuntime).logs.logs.register(gate, threads = true, hostStream = false)
        return built
    }

    private data class Fixture(val root: File, val thread: String, val expected: List<Any>)
    private enum class Read {
        QUERY, REPLAY;
        suspend fun read(diagnostics: RuntimeDiagnostics, thread: String): List<Any> = when (this) {
            QUERY -> diagnostics.querySessionEvents(SessionEventQuery(thread))
            REPLAY -> diagnostics.replaySessionEvents(thread, "one")
        }
    }
}

private open class ColdGate(private val thread: String) : Projection<Int> {
    override val id = "diagnostics-lifetime-gate"
    override val version = 1
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    @Volatile var enabled = true
    override fun initial() = 0
    override fun apply(state: Int, record: LogRecord, ctx: FoldContext): Int {
        if (enabled && ctx.threadId == thread && record.type == RecordType.RUN_FINISHED.wireName) hit()
        return state + 1
    }
    override fun encode(state: Int): JsonElement = JsonPrimitive(state)
    override fun decode(json: JsonElement): Int = json.jsonPrimitive.int
    protected open fun hit() { hold() }
    fun hold() { entered.countDown(); check(release.await(15, TimeUnit.SECONDS)) { "The diagnostic read was never released" } }
    fun awaitEntered() { assertTrue("the diagnostic read did not enter its gate", entered.await(10, TimeUnit.SECONDS)) }
}

/** Arms during cold folding, then blocks the first cursor opened after that fold has returned its log handle. */
private class RecordGate(thread: String) : ColdGate(thread) {
    val armed = AtomicBoolean()
    override fun hit() { armed.set(true) }
}

private class CoordinatingGate(private val coordinate: () -> Unit) : ColdGate("cold") {
    @Volatile var coordinated = false
    init { enabled = false }
    override fun hit() {
        hold()
        val completed = CountDownLatch(1)
        // A bounded worker makes the bad lock ordering fail without leaving the test process deadlocked.
        Thread({ coordinate(); completed.countDown() }, "diagnostic-coordination-control").apply { isDaemon = true; start() }
        coordinated = completed.await(1, TimeUnit.SECONDS)
    }
}

private class GatedFactory(private val gate: RecordGate) : LogStorageFactory {
    private val delegate = JdbcLogStorage.Factory()
    override val name get() = delegate.name
    override fun syncDirectory(dir: File) = delegate.syncDirectory(dir)
    override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
        val storage = delegate.open(database, readOnly, init)
        return object : LogStorage by storage {
            override fun records(log: Long, from: Long, to: Long): RowCursor {
                if (gate.armed.compareAndSet(true, false)) gate.hold()
                return storage.records(log, from, to)
            }
        }
    }
}
