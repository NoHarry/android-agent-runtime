@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SideUsage
import cc.noharry.agent.Usage
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.server.Delivery
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeliveryRecordedDurabilityTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aRecordedSpanCutBeforeItsUserCannotConsumeASaidDeliveryAndCanRetryOnce() = prefixRetry("start")
    @Test fun aRecordedSpanCutAfterItsUserCannotConsumeASaidDeliveryAndCanRetryOnce() = prefixRetry("user")
    @Test fun aRecordedSpanCutAfterExternalAndUsageCannotConsumeASaidDeliveryAndCanRetryOnce() = prefixRetry("usage")

    private fun prefixRetry(cut: String) = runBlocking {
        val root = temporary.newFolder()
        fun store() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val before = store()
        val journal = DeliveryJournal { before }
        journal.enqueue("plans", Delivery("shown", "title", "quoted", said = "spoken reply", key = "cut", threadId = "target"))
        val claim = journal.claim("cut", "target", steering = false)!!
        val turn = RecordedTurn("shown", "spoken reply", "plan", forModel = "external-retry-marker", turnId = claim.claim!!.turn,
            usage = listOf(SideUsage("voice", "retry-model", Usage(11, 7))))
        before.record("target", turn)
        val cutoff = before.query(SessionEventQuery("target")).single {
            when (cut) {
                "start" -> it.payload is SessionEventPayload.RunStarted
                "user" -> it.payload is SessionEventPayload.UserMessage
                else -> it.payload is SessionEventPayload.UsageRecorded
            }
        }.seq
        journal.closeAndJoin(); before.closeAndJoin()
        truncate(root, cutoff)
        val reopened = store()
        val restored = DeliveryJournal { reopened }
        try {
            assertNull("A durable run.started alone does not prove the recorded reply reached F8", restored.completeIfRecorded("cut"))
            assertEquals(1, restored.pending().size)
            assertEquals(TurnStatus.COMPLETED, reopened.record("target", turn).status)
            assertEquals("RECORDED", restored.completeIfRecorded("cut")?.outcome)
            assertTrue(restored.pending().isEmpty())
            val usage = reopened.usage().single { it.model == "retry-model" }
            assertEquals(1, usage.requests)
            assertEquals(Usage(11, 7), usage.usage)
        } finally { restored.closeAndJoin(); reopened.closeAndJoin() }
        val requests = mutableListOf<ModelRequest>()
        val model = object : ModelClient {
            override fun complete(request: ModelRequest) = flow {
                requests += request
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        try {
            runtime.resumeThread("target").run("next request")
            assertEquals(1, requests.single().messages.count { "external-retry-marker" in it.content })
        } finally { runtime.closeAndJoin() }
    }

    private fun truncate(root: java.io.File, cutoff: Long) {
        // A valid prefix after a process loss while a large recorded span was being streamed in write chunks.
        DriverManager.getConnection("jdbc:sqlite:${root.resolve("log.db").absolutePath}").use { db ->
            val log = db.createStatement().use { statement -> statement.executeQuery("SELECT log FROM logs WHERE thread='target'").use { rows -> rows.next(); rows.getLong(1) } }
            db.prepareStatement("DELETE FROM records WHERE id>? AND id<=?").use { statement ->
                statement.setLong(1, LogSchema.recordId(log, cutoff)); statement.setLong(2, LogSchema.recordId(log, LogSchema.MAX_SEQ)); statement.executeUpdate()
            }
            for (table in listOf("snapshots", "indexes")) db.prepareStatement("DELETE FROM $table WHERE log=?").use { statement ->
                statement.setLong(1, log); statement.executeUpdate()
            }
        }
    }

    @Test fun aCompleteRecordedSpanIsStillAcknowledgedAfterRestart() = runBlocking {
        val root = temporary.newFolder()
        fun store() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
        val before = store()
        val journal = DeliveryJournal { before }
        journal.enqueue("plans", Delivery("shown", "title", "quoted", said = "spoken", key = "whole", threadId = "target"))
        val row = journal.claim("whole", "target", steering = false)!!
        before.record("target", RecordedTurn("shown", "spoken", "plan", turnId = row.claim!!.turn))
        journal.closeAndJoin(); before.closeAndJoin()
        val reopened = store()
        val restored = DeliveryJournal { reopened }
        try { assertEquals("RECORDED", restored.completeIfRecorded("whole")?.outcome) }
        finally { restored.closeAndJoin(); reopened.closeAndJoin() }
    }
}
