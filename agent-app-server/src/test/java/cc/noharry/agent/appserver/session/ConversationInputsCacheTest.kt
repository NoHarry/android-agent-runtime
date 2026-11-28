@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.*
import cc.noharry.agent.appserver.runtime.RuntimeMultiSessionRuntimeStub
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// A refresh can reach Android logging when a concurrent deletion interrupts a list read.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ConversationInputsCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun refreshingTheSelectedThreadAlsoRefreshesChangedAndNewBackgroundThreadsEvenWithAnUnchangedClock() = runBlocking {
        val root = temporary.newFolder()
        var now = 100L
        val store = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore().also { freezeLogClock(it) { now } }
        })
        try {
            store.record("background", RecordedTurn("before", "one", "external", turnId = "before"))
            store.record("selected", RecordedTurn("selected", "two", "external", turnId = "selected"))
            val cache = ConversationInputsCache.forTest(store)
            cache.refresh("selected")
            val at = cache.listSessions().single { it.sessionId == "background" }.updatedAtEpochMillis
            store.record("background", RecordedTurn("after", "three", "external", turnId = "after"))
            store.record("new", RecordedTurn("new", "four", "external", turnId = "new"))
            cache.refresh("selected")
            assertEquals(at, cache.listSessions().single { it.sessionId == "background" }.updatedAtEpochMillis)
            assertEquals("after", cache.previousExchange("background")?.turnId)
            assertEquals(2, cache.listSessions().single { it.sessionId == "background" }.turnCount)
            assertEquals("new", cache.previousExchange("new")?.turnId)
            now = 5
            store.record("background", RecordedTurn("backwards", "five", "external", turnId = "backwards"))
            cache.refresh("selected")
            assertEquals("backwards", cache.previousExchange("background")?.turnId)
            assertEquals(3, cache.readTurns("background").size)
        } finally { store.closeAndJoin() }
    }

    @Test fun listAndPreviousExchangeRebuildFromTheLogAndKeepAFailedLatestBoundary() = runBlocking {
        val root = temporary.newFolder()
        fun store() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        val store = store()
        val cache = ConversationInputsCache.forTest(store)
        store.record("one", RecordedTurn("first", "offer", "external", turnId = "one-a",
            forModel = "Active runtime skill: carried\nbody\nActive runtime skill: ignored"))
        store.record("two", RecordedTurn("other", "answer", "external", turnId = "two-a"))
        store.record("one", RecordedTurn("follow up", "failed", "startup", status = TurnStatus.FAILED,
            error = TurnError("FAILED", "fixture", true), turnId = "one-b"))
        cache.refresh("one")
        assertEquals(setOf("one", "two"), cache.listSessions().map { it.sessionId }.toSet())
        assertEquals(2, cache.readTurns("one").size)
        assertEquals("one-b", cache.previousExchange("one")?.turnId)
        assertEquals("FAILED", cache.previousExchange("one")?.status)
        assertEquals(setOf("carried"), cache.carriedSkills("one"))
        val summaries = cache.listSessions()
        val before = cache.readTurns("one")
        store.closeAndJoin()
        val reopened = store()
        try {
            val rebuilt = ConversationInputsCache.forTest(reopened)
            rebuilt.refresh("one")
            assertEquals(summaries, rebuilt.listSessions())
            assertEquals(before, rebuilt.readTurns("one"))
            reopened.deleteThread("one")
            rebuilt.refresh("two")
            assertEquals(listOf("two"), rebuilt.listSessions().map { it.sessionId })
            assertTrue(rebuilt.readTurns("one").isEmpty())
            assertTrue(root.walkTopDown().none { it.name in setOf("turns.jsonl", "meta.json", "index.json") })
        } finally { reopened.closeAndJoin() }
    }

    @Test fun clearingDuringARefreshPreventsItsLateResultFromRepopulatingTheCache() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = object : RuntimeMultiSessionRuntimeStub() {
            override suspend fun listThreads(): List<ThreadInfo> {
                entered.complete(Unit); release.await()
                return listOf(ThreadInfo("old", 1, 2, ThreadStatus.IDLE))
            }
        }
        val store = AppConversations(temporary.newFolder(), create = { runtime })
        try {
            val cache = ConversationInputsCache.forTest(store)
            val refresh = async { cache.refresh("old") }
            entered.await()
            cache.clear()
            release.complete(Unit)
            refresh.await()
            assertTrue(cache.listSessions().isEmpty())
            assertNull(cache.previousExchange("old"))
        } finally { store.closeAndJoin() }
    }

    @Test fun refreshToleratesConcurrentlyDeletedThreadWithoutFailingSelectedRefresh() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore()
        })
        try {
            store.ensureThread("ephemeral")
            store.record("selected", RecordedTurn("hello", "world", "external", turnId = "t1"))
            val cache = ConversationInputsCache.forTest(store)
            val deleter = async(Dispatchers.IO) {
                repeat(15) { i ->
                    val id = "ephemeral-$i"
                    store.ensureThread(id)
                    store.deleteThread(id)
                }
                store.deleteThread("ephemeral")
            }
            val refresher = async(Dispatchers.IO) {
                repeat(20) { cache.refresh("selected") }
            }
            deleter.await()
            refresher.await()
            cache.refresh("selected")
            assertEquals(listOf("selected"), cache.listSessions().map { it.sessionId })
            assertEquals(1, cache.readTurns("selected").size)
        } finally { store.closeAndJoin() }
    }
}

/** Test-only clock injection into the real store, with no changes to its timestamp or sequence rules. */
private fun freezeLogClock(runtime: AgentRuntime, clock: () -> Long) {
    fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(owner) }
    val logs = field(field(runtime, "logs"), "logs")
    logs.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(logs, clock)
}
