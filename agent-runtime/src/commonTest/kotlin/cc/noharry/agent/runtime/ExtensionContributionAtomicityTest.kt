@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.ExtensionWorkRequest
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ExtensionContributionAtomicityTest {
    @Test
    fun extensionEventsAndWorkCommitAtomicallyAndIdempotentlyWithRedaction() = runTest {
        val store = MemorySessionStore()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
        }
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model, nowMillis = { 1_000L }))
        val session = runtime.createSession()
        val contribution = ExtensionContribution(
            operationId = "ext-op-1",
            streamId = session.id.value,
            events = listOf(
                ExtensionEventRecord("board", "task_created", """{"taskId":"t1","token":"Bearer sk-secret-token-999999"}"""),
                ExtensionEventRecord("mailbox", "sent", """{"msgId":"m1","to":"peer-1"}"""),
            ),
            work = listOf(
                ExtensionWorkRequest("del-ext-1", session.id.value, "mailbox.deliver", """{"msgId":"m1"}"""),
            ),
            durability = ExtensionDurability.BARRIER,
        )

        val first = runtime.contributeExtension(session.id, contribution)
        assertIs<CommitResult.Committed>(first)
        val duplicate = runtime.contributeExtension(session.id, contribution)
        assertIs<CommitResult.Duplicate>(duplicate)

        val pendingWork = store.listPendingWork(TreeId(session.id.value), StreamId.forSession(session.id))
        assertEquals(1, pendingWork.size)
        assertEquals("mailbox.deliver", pendingWork.single().kind)

        val replayed = session.events(SessionCursor.START).take(2).toList()
        val boardEv = assertIs<SessionEvent.Extension>(replayed[0])
        val mailEv = assertIs<SessionEvent.Extension>(replayed[1])
        assertEquals("board", boardEv.namespace)
        assertEquals("task_created", boardEv.eventType)
        assertFalse(boardEv.payloadJson.contains("sk-secret-token-999999"))
        assertEquals("mailbox", mailEv.namespace)
        assertEquals("sent", mailEv.eventType)
        assertTrue(boardEv.sequence < mailEv.sequence)
        runtime.shutdown()
    }
}
