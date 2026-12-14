@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.reliability.*
import cc.noharry.agent.runtime.log.RuntimeLogs
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ThreadExecutionIdentityTest {
    @Test fun identicalTurnIdsInDifferentThreadsHaveIndependentExecutionsAndDiagnostics() = runBlocking {
        val root = threadRoot()
        val model = ThreadScriptModel(listOf(finishEvents("first"), finishEvents("second")))
        val starts = mutableListOf<HookContext>()
        val finishes = mutableListOf<HookContext>()
        val ids = mutableMapOf<String, String>()
        threadBuilder(model, root).hook(object : RuntimeHook {
            override suspend fun onTurnStarted(context: HookContext) { starts += context }
            override suspend fun onTurnFinished(result: TurnResult, context: HookContext) { finishes += context }
        }).build().use { runtime ->
            listOf("a", "b").forEach { threadId ->
                val thread = runtime.startThread(ThreadOptions(threadId = threadId))
                val result = thread.run("hello", TurnOptions(turnId = "same"))
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertTrue(result.items.all { it.turnId == "same" })
                val snapshot = checkNotNull(runtime.diagnostics.getRunState(threadId, "same"))
                ids[threadId] = snapshot.runId
                assertEquals(threadId, snapshot.sessionId)
                assertNotEquals("same", snapshot.runId)
                val events = runtime.diagnostics.replaySessionEvents(threadId, "same")
                assertTrue(events.isNotEmpty())
                assertTrue(events.all { it.spanId == snapshot.runId && it.turnId == "same" })
                assertEquals(events, runtime.diagnostics.querySessionEvents(SessionEventQuery(threadId, turnId = "same")))
                assertEquals(result, thread.run("duplicate", TurnOptions(turnId = "same")))
            }
            assertNotEquals(ids["a"], ids["b"])
            assertEquals(2, model.requests.size)
            assertEquals(starts, finishes)
            assertTrue(starts.all { it.requestId == "same" && it.runId == ids[it.sessionId] })
        }
        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { runtime ->
            ids.forEach { (threadId, executionId) ->
                assertEquals(executionId, runtime.diagnostics.getRuntimeResult(threadId, "same")?.runId)
            }
            assertNull(runtime.diagnostics.getRunState("missing", "same"))
        }
    }

    @Test fun anAttemptAProcessDeathCutIsEndedAndTheSameTurnStartsFreshAfterRestart() = runBlocking {
        val root = threadRoot()
        val storageRoot = File(root, "storage")
        // A process died in the turn: its log holds the attempt's span, never ended.
        RuntimeLogs.open(storageRoot, JdbcLogStorage.Factory()).use { logs ->
            val log = logs.logs.create(
                "crashed", ThreadCreatedRecord("crashed", 1L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val span = TurnLog(log, SpanRef("old-execution", "retry"))
            span.append(RunStartedRecord(RunKind.MODEL, attempt = 1, approvalPolicy = ApprovalPolicy.ASK, ledgerSalt = span.ledgerSalt))
            span.userMessage(UserMessageRecord(text = "retry"))
            span.flush()
        }
        val model = ThreadScriptModel(listOf(finishEvents("recovered")))
        threadBuilder(model, root).build().use { runtime ->
            val thread = runtime.resumeThread("crashed")
            val result = thread.run("retry", TurnOptions(turnId = "retry"))
            assertEquals(TurnStatus.COMPLETED, result.status)
            // The turn's second span is its second attempt (4.2), counted from its log.
            val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open("crashed"))
            val latest = checkNotNull(runtime.reads.execution(log, "retry"))
            assertNotEquals("old-execution", latest)
            assertEquals(2, checkNotNull(RunRecords.span(log, latest)).attempt)
            assertEquals(latest, runtime.diagnostics.getRunState("crashed", "retry")?.runId)
            // The cut attempt was ended by repair when the thread's log loaded (4.1), not by the next turn.
            val cut = checkNotNull(RunRecords.span(log, "old-execution"))
            assertEquals(RuntimeRunStatus.CANCELLED, RunRecords.status(cut))
            assertEquals("PROCESS_ENDED", RunRecords.result(cut)?.errorCode)
            assertEquals(result, thread.run("again", TurnOptions(turnId = "retry")))
            assertEquals(1, model.requests.size)
        }
    }

    @Test fun aSavedResultKeepsItsDiagnosticsAfterARestart() = runBlocking {
        val root = threadRoot()
        threadBuilder(ThreadScriptModel(listOf(finishEvents("original answer"))), root).build().use { runtime ->
            runtime.startThread(ThreadOptions(threadId = "saved")).run("hello", TurnOptions(turnId = "done"))
        }
        threadBuilder(ThreadScriptModel(listOf(finishEvents("new answer"))), root).build().use { runtime ->
            runtime.resumeThread("saved").run("new", TurnOptions(turnId = "next"))
            val previous = checkNotNull(runtime.diagnostics.getRuntimeResult("saved", "done"))
            assertEquals(RuntimeRunStatus.COMPLETED, previous.status)
            assertEquals("original answer", previous.response)
        }
    }
}
