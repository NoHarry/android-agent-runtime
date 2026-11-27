@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.agent.appserver.usage

import cc.noharry.agent.SideUsage
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BufferedPluginUsageTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aThirtySecondBatchCombinesOnlyTheSameLogPurposeAndModel() = runTest {
        val written = mutableListOf<Pair<String?, SideUsage>>()
        val usage = BufferedPluginUsage(this, append = { id, value -> written += id to value })
        usage.record("one", "voice.judge", "model", ModelUsage(1, 10, outputTokens = 3))
        usage.record("one", "voice.judge", "model", ModelUsage(1, 20, outputTokens = 4))
        usage.record("two", "voice.judge", "model", ModelUsage(1, 5))
        usage.record(null, "check", "model", ModelUsage(1, 7))
        advanceTimeBy(29_999); runCurrent()
        assertTrue(written.isEmpty())
        advanceTimeBy(1); runCurrent()
        assertEquals(3, written.size)
        val first = written.single { it.first == "one" }.second
        assertEquals(2, first.requests)
        assertEquals(30, first.usage.inputTokens)
        assertEquals(7, first.usage.outputTokens)
        usage.closeAndJoin()
    }

    @Test fun aRecordArrivingDuringAFlushRemainsForTheNextFlushAndCloseDrainsIt() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<SideUsage>()
        val usage = BufferedPluginUsage(this, append = { _, value ->
            if (written.isEmpty()) { entered.complete(Unit); release.await() }
            written += value
        })
        usage.record("thread", "voice.ack", "model", ModelUsage(1, 10))
        val flush = async { usage.flush("thread", onlyThread = true) }
        entered.await()
        usage.record("thread", "voice.ack", "model", ModelUsage(1, 20))
        release.complete(Unit); flush.await()
        assertEquals(listOf(10), written.map { it.usage.inputTokens })
        usage.closeAndJoin()
        assertEquals(listOf(10, 20), written.map { it.usage.inputTokens })
        assertTrue(runCatching { usage.record("thread", "voice.ack", "model", ModelUsage(1)) }.isFailure)
    }

    @Test fun aPartialWriteFailureRetriesOnlyTheUncommittedRemainderAndPreservesLongCounts() = runTest {
        val written = mutableListOf<SideUsage>()
        var fail = true
        val usage = BufferedPluginUsage(this, append = { _, value ->
            if (written.size == 1 && fail) { fail = false; throw IOException("fixture full") }
            written += value
        })
        usage.record("thread", "tool-search", "model", ModelUsage(2, Int.MAX_VALUE.toLong() + 5))
        assertTrue(runCatching { usage.flush() }.isFailure)
        usage.flush()
        assertEquals(2, written.size)
        assertEquals(2, written.sumOf { it.requests })
        assertEquals(Int.MAX_VALUE.toLong() + 5, written.sumOf { it.usage.inputTokens.toLong() })
        usage.closeAndJoin()
    }

    @Test fun stopFencesTheProducerBeforeAnAsynchronousCloseWaitsForStorage() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<SideUsage>()
        val usage = BufferedPluginUsage(this, append = { _, value ->
            entered.complete(Unit); release.await(); written += value
        })
        usage.record("thread", "voice.judge", "model", ModelUsage(1, 10))
        usage.stop()
        assertTrue(runCatching { usage.record("thread", "late", "model", ModelUsage(1)) }.isFailure)
        val closing = async { usage.closeAndJoin() }
        entered.await()
        assertFalse(closing.isCompleted)
        release.complete(Unit)
        closing.await()
        assertEquals(listOf(10), written.map { it.usage.inputTokens })
    }

    @Test fun clearingTheOldBatchKeepsThePluginUsageServiceAvailableForNewData() = runTest {
        val written = mutableListOf<SideUsage>()
        val usage = BufferedPluginUsage(this, append = { _, value -> written += value })
        usage.record("thread", "voice.judge", "model", ModelUsage(1, 10))
        usage.discardPending()
        usage.record("thread", "voice.judge", "model", ModelUsage(1, 7))
        usage.closeAndJoin()
        assertEquals(listOf(7), written.map { it.usage.inputTokens })
    }

    @Test fun hostAndThreadUsageSurviveAReopenAndADeletedThreadCannotBeRecreatedByALateBatch() = runBlocking {
        val root = temporary.newFolder()
        fun store() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val first = store()
        first.ensureThread("thread")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val usage = BufferedPluginUsage(scope, append = { id, value ->
            if (id == null) first.hostLog.recordUsage(value) else first.recordUsageIfExists(id, value)
        })
        try {
            usage.record("thread", "voice.judge", "model", ModelUsage(1, 10, outputTokens = 2))
            usage.record(null, "check", "model", ModelUsage(1, 7))
            usage.closeAndJoin()
            assertEquals(17, first.usage().single().usage.inputTokens)
            assertEquals(10, first.threadUsage().single().input)
            first.closeAndJoin()
            val reopened = store()
            try {
                assertEquals(17, reopened.usage().single().usage.inputTokens)
                reopened.deleteThread("thread")
                assertNull(reopened.recordUsageIfExists("thread", SideUsage("late", "model", cc.noharry.agent.Usage(99))))
                assertTrue(reopened.listThreads().isEmpty())
                assertEquals(7, reopened.usage().single().usage.inputTokens)
            } finally { reopened.closeAndJoin() }
        } finally { scope.cancel(); first.closeAndJoin() }
    }
}
