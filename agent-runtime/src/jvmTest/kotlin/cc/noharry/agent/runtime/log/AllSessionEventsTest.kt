@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.ThreadScriptModel
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AllSessionEventsTest {
    @Test fun allLogsIncludeNewThreadsAndTheHostStreamAndPreserveTheirOwnOrder() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().model(ThreadScriptModel(emptyList())).build()
        try {
            val events = CopyOnWriteArrayList<SessionEvent>()
            val hostBefore = runtime.hostLog.events().lastOrNull()?.seq ?: -1
            val subscription = runtime.diagnostics.subscribeAllSessionEvents { events += it }
            val one = runtime.startThread(ThreadOptions(threadId = "one"))
            val two = runtime.startThread(ThreadOptions(threadId = "two"))
            one.record(RecordedTurn("first", "answer one", "probe"))
            runtime.hostLog.appendFact(fact("host"))
            two.record(RecordedTurn("second", "answer two", "probe"))
            one.appendFact(fact("thread"))
            (runtime as DefaultThreadRuntime).logs.logs.delivery.awaitIdle()
            subscription.close()
            assertEquals(setOf("", "one", "two"), events.map { it.threadId }.toSet())
            assertEquals(runtime.diagnostics.querySessionEvents(SessionEventQuery("one")), events.filter { it.threadId == "one" })
            assertEquals(runtime.diagnostics.querySessionEvents(SessionEventQuery("two")), events.filter { it.threadId == "two" })
            assertEquals(runtime.hostLog.events(afterSeq = hostBefore), events.filter { it.threadId.isEmpty() })
            assertTrue(events.groupBy { it.threadId }.values.all { rows -> rows.map { it.seq } == rows.map { it.seq }.sorted() })
            val before = events.size
            one.appendFact(fact("after-close"))
            runtime.logs.logs.delivery.awaitIdle()
            assertEquals(before, events.size)
        } finally { runtime.closeAndJoin() }
    }

    @Test fun subscribingWhileOldRecordsAreQueuedDoesNotReplayThoseRecords() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().model(ThreadScriptModel(emptyList())).build()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "parent"))
            val logs = (runtime as DefaultThreadRuntime).logs.logs
            logs.delivery.awaitIdle()
            val blocking = runtime.diagnostics.subscribeSessionEvents(thread.id) {
                if ((it.payload as? SessionEventPayload.Fact)?.kind == "blocking") {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            thread.appendFact(fact("blocking"))
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            thread.appendFact(fact("queued-before"))
            val events = CopyOnWriteArrayList<SessionEvent>()
            val subscription = runtime.diagnostics.subscribeAllSessionEvents { events += it }
            thread.appendFact(fact("queued-after"))
            release.countDown()
            logs.delivery.awaitIdle()
            assertEquals(listOf("queued-after"), events.map { (it.payload as SessionEventPayload.Fact).kind })
            subscription.close(); blocking.close()
        } finally { release.countDown(); runtime.closeAndJoin() }
    }

    @Test fun closingAnObserverAlsoRemovesItsAlreadyQueuedNotifications() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().model(ThreadScriptModel(emptyList())).build()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val events = CopyOnWriteArrayList<String>()
            val subscription = runtime.diagnostics.subscribeAllSessionEvents { event ->
                val kind = (event.payload as? SessionEventPayload.Fact)?.kind ?: return@subscribeAllSessionEvents
                events += kind
                if (kind == "first") {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            runtime.hostLog.appendFact(fact("first"))
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            runtime.hostLog.appendFact(fact("queued"))
            subscription.close()
            release.countDown()
            (runtime as DefaultThreadRuntime).logs.logs.delivery.awaitIdle()
            assertEquals(listOf("first"), events.toList())
        } finally { release.countDown(); runtime.closeAndJoin() }
    }

    private fun fact(kind: String) = FactInput("probe", kind, SessionJson.Object(emptyMap()))
}
