@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.*
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.model.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordedTurnRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun interruptedRecordedPrefixesRetryOnceWithoutRepeatingExternalHistoryOrSideUsage() = runBlocking {
        for (prefix in 0..2) {
            val root = temporary.newFolder()
            val turn = RecordedTurn("shown", "reply", "plan", forModel = "quoted recorded exchange", turnId = "stable",
                usage = listOf(SideUsage("fixture.side", "fixture", Usage(7, 3))))
            seed(root, turn, prefix)
            val requests = CopyOnWriteArrayList<ModelRequest>()
            val model = object : ModelClient {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                override fun complete(request: ModelRequest) = flowOf(ModelEvent.TextDelta("next reply"), ModelEvent.Completed).also { requests += request }
            }
            val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
            try {
                val thread = runtime.resumeThread("target")
                val result = thread.record(turn)
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertEquals("reply", result.finalResponse)
                assertEquals(Usage(7, 3), result.usage)
                assertEquals(result, thread.record(turn))
                val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open("target"))
                assertEquals(1, log.read(HistoryProjection) { it.nodes.count { node -> node.origin == MessageOrigin.EXTERNAL } })
                thread.run("next")
                val history = requests.single().messages.joinToString("\n") { it.content }
                assertEquals(1, Regex("quoted recorded exchange").findAll(history).count())
                val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("target"))
                assertEquals(1, events.count { it.payload is SessionEventPayload.UsageRecorded })
            } finally { runtime.closeAndJoin() }
        }
    }

    private suspend fun seed(root: File, turn: RecordedTurn, prefix: Int) {
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try {
            runtime.startThread(ThreadOptions(threadId = "target"))
            val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open("target"))
            val span = SpanRef("interrupted", requireNotNull(turn.turnId))
            log.append(RunStartedRecord(RunKind.RECORDED, 1, turn.tag, approvalPolicy = ApprovalPolicy.ASK), span)
            if (prefix >= 1) log.append(UserMessageRecord(turn.shown), span)
            if (prefix == 2) {
                log.append(MessageRecord(MessageOrigin.EXTERNAL, LoggedMessage("user", LoggedText.Inline(requireNotNull(turn.forModel)))), span)
                log.append(Facts.usage(turn.usage.single(), null, log.store.clock()), span)
            }
            log.flush()
        } finally { runtime.closeAndJoin() }
    }

    @Test fun aLargeRecordedExchangeCommitsAllItsRowsInOneTransaction() = runBlocking {
        val capture = CapturedCommits(JdbcLogStorage.Factory())
        val runtime = AgentRuntimeBuilder.create().storage(temporary.newFolder()).storageDriver(capture).buildStore()
        try {
            runtime.startThread(ThreadOptions(threadId = "target")).record(RecordedTurn("shown", "r".repeat(800_000), "plan",
                forModel = "m".repeat(800_000), turnId = "large"))
            val batches = capture.rows.filter { rows -> rows.any { it.turn == "large" } }
            assertEquals(1, batches.size)
            assertTrue(batches.single().any { it.type == "run.started" })
            assertTrue(batches.single().any { it.type == "run.finished" })
            assertTrue(batches.single().any { it.type == "message" })
        } finally { runtime.closeAndJoin() }
    }

    private class CapturedCommits(private val factory: LogStorageFactory) : LogStorageFactory by factory {
        val rows = CopyOnWriteArrayList<List<RecordRow>>()
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = factory.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) { storage.commit(batch); rows += batch.rows }
            }
        }
    }
}
