@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppConversationsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun twoConversationsAndTheHostStreamUseOneDatabaseAndSurviveAReopen() = runBlocking {
        val root = temporary.newFolder()
        val builds = AtomicInteger()
        fun create() = AgentRuntimeBuilder.create().storage(root).buildStore().also { builds.incrementAndGet() }
        val store = AppConversations(root, create = { create() })
        store.record("first", RecordedTurn("hello", "one", "external", turnId = "r1"))
        store.record("second", RecordedTurn("hello", "two", "external", turnId = "r2"))
        store.hostLog.appendFact(FactInput("app", "boot", SessionJson.Object(emptyMap())))
        assertEquals(1, builds.get())
        assertEquals(setOf("first", "second"), store.listThreads().map { it.id }.toSet())
        assertTrue(store.items("missing").isEmpty())
        assertEquals(2, store.listThreads().size)
        val before = store.query(SessionEventQuery("first"))
        store.closeAndJoin()
        val reopened = AppConversations(root, create = { create() })
        try {
            assertEquals(before, reopened.query(SessionEventQuery("first")))
            assertTrue(reopened.hostLog.events().any { it.type == SessionEventType.FACT })
            reopened.deleteThread("first")
            assertEquals(listOf("second"), reopened.listThreads().map { it.id })
            assertTrue(root.listFiles().orEmpty().all { it.name in setOf("log.db", "log.db-wal", "log.db-shm", "writer.lock") })
        } finally { reopened.closeAndJoin() }
    }

    @Test fun clearClosesOnlyAfterAnAdmittedReadFinishesAndRefusesNewWork() = runBlocking {
        val root = temporary.newFolder()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = AtomicBoolean()
        val runtime = object : StoreStub() {
            override suspend fun listThreads(): List<ThreadInfo> { entered.complete(Unit); release.await(); return emptyList() }
            override suspend fun closeAndJoin() { closed.set(true) }
        }
        val store = AppConversations(root, create = { runtime })
        val read = async { store.listThreads() }
        entered.await()
        val closing = async { store.closeAndJoin() }
        withTimeout(5_000) { while (!store.isClosing) yield() }
        assertFalse(closed.get())
        assertFalse(closing.isCompleted)
        val rejected = async { runCatching { store.listThreads() }.exceptionOrNull() }
        assertTrue(withTimeout(5_000) { rejected.await() } is IllegalStateException)
        release.complete(Unit)
        read.await()
        closing.await()
        assertTrue(closed.get())
        store.closeAndJoin()
        Unit
    }

    @Test fun failedPreparationClosesItsRuntimeAndCanBeRetried() = runBlocking {
        val root = temporary.newFolder()
        val closed = AtomicInteger()
        val prepares = AtomicInteger()
        val store = AppConversations(root, create = { object : StoreStub() { override suspend fun closeAndJoin() { closed.incrementAndGet() } } },
            prepare = { if (prepares.incrementAndGet() == 1) error("retry import") })
        assertTrue(runCatching { store.open() }.isFailure)
        assertEquals(1, closed.get())
        store.open()
        store.closeAndJoin()
        assertEquals(2, closed.get())
    }

    @Test fun backgroundInitializationGatesAdmissionUntilItFinishes() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val runtime = object : StoreStub() {
            override suspend fun listThreads() = listOf(ThreadInfo("current", 1, 2, ThreadStatus.IDLE, "Title"))
        }
        val store = AppConversations(temporary.newFolder(), create = { runtime },
            initialize = { calls.incrementAndGet(); entered.complete(Unit); release.await() })
        try {
            store.begin()
            entered.await()
            val admission = async { store.open() }
            yield()
            assertFalse(admission.isCompleted)
            release.complete(Unit)
            admission.await()
            assertEquals("Title", store.listThreads().single().title)
            store.open()
            assertEquals(1, calls.get())
        } finally { release.complete(Unit); store.closeAndJoin() }
    }

    @Test fun clearJoinsBackgroundInitializationWithoutHoldingItsAdmissionLock() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = AtomicBoolean()
        val store = AppConversations(temporary.newFolder(), create = {
            object : StoreStub() { override suspend fun closeAndJoin() { closed.set(true) } }
        }, initialize = { entered.complete(Unit); release.await() })
        store.begin()
        entered.await()
        val clearing = async { store.closeAndJoin() }
        withTimeout(1_000) { while (!store.isClosing) yield() }
        assertFalse(closed.get())
        assertTrue(runCatching { withTimeout(1_000) { store.listThreads() } }.exceptionOrNull() is IllegalStateException)
        release.complete(Unit)
        withTimeout(1_000) { clearing.await() }
        assertTrue(closed.get())
    }

    @Test fun aFailedBackgroundInitializationRetriesOnTheNextAdmission() = runBlocking {
        val calls = AtomicInteger()
        val store = AppConversations(temporary.newFolder(), create = { object : StoreStub() {} },
            initialize = { if (calls.incrementAndGet() == 1) error("synthetic startup failure") })
        try {
            assertTrue(runCatching { store.open() }.isFailure)
            store.open()
            assertEquals(2, calls.get())
        } finally { store.closeAndJoin() }
    }
}

private abstract class StoreStub : AgentRuntime {
    override fun startThread(options: ThreadOptions): AgentThread = error("no model turns")
    override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread = error("no model turns")
    override suspend fun listThreads(): List<ThreadInfo> = emptyList()
    override suspend fun deleteThread(threadId: String) = Unit
    override fun close() = Unit
    override val diagnostics get() = error("not used")
}
