@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.Approval
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.INTERRUPTED_CONFIRMATION_RESULT
import cc.noharry.agent.kernel.core.loop.processEndedRunNotice
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RequestRebuildTest`'s scenario 11 (`docs/design/log-as-source-detail.md` 2.5, 4.1, 4.3): the process dies at a flush
 * point of a turn, the root is opened again, repair closes what the turn left open, and the next turn's request shows
 * the interrupted run with its notice; every request of the thread, before and after the death, rebuilds byte-equal
 * from the log, live and read back.
 */
class RequestRebuildRestartTest {
    @Test
    fun aDeathOnceTheRequestIsDurableLeavesTheRunWithItsNotice() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) {
                sent.complete(Unit)
                awaitCancellation()
            }
            emitAll(finish("It did not get to it."), ModelEvent.Completed)
        }
        val next = dieThenGoOn(model, sent) { thread -> thread.runStreamed("Read the cabin.").collect {} }
        assertEquals("Read the cabin.", next.first().content)
        assertEquals(processEndedRunNotice().content, next[next.size - 2].content)
    }

    @Test
    fun aDeathWhileAnActingCallRunsShowsItsOutcomeUnknown() = runBlocking {
        val running = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
            else emitAll(finish("Unknown."), ModelEvent.Completed)
        }
        val next = dieThenGoOn(model, running, hang = running) { thread -> thread.runStreamed("Open the window.").collect {} }
        val result = next.single { it.role == "tool" && it.toolCallId == "c1" }
        assertTrue(result.content, result.content.contains(TOOL_OUTCOME_UNKNOWN_CODE))
        assertEquals(processEndedRunNotice().content, next[next.size - 2].content)
    }

    @Test
    fun aDeathWhileAnApprovalWaitsCancelsItAndTheCallNeverRan() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
            else emitAll(finish("It was not opened."), ModelEvent.Completed)
        }
        val next = dieThenGoOn(model, asked, ask = true) { thread ->
            thread.runStreamed("Open the window.").collect { event ->
                if (event is ThreadEvent.ItemStarted && event.item is Approval) asked.complete(Unit)
            }
        }
        assertEquals(INTERRUPTED_CONFIRMATION_RESULT, next.single { it.role == "tool" && it.toolCallId == "c1" }.content)
        assertEquals(processEndedRunNotice().content, next[next.size - 2].content)
    }

    /**
     * A thread's turn runs by [turn] until [point], when the process dies; a new runtime opens the root and the thread's
     * next turn runs. The window tool acts; it hangs once [hang] is given and asks first when [ask]. The next turn's
     * request; every request rebuilds.
     */
    private suspend fun kotlinx.coroutines.CoroutineScope.dieThenGoOn(
        model: RecordingModel,
        point: CompletableDeferred<Unit>,
        hang: CompletableDeferred<Unit>? = null,
        ask: Boolean = false,
        turn: suspend (cc.noharry.agent.AgentThread) -> Unit,
    ): List<ModelMessage> {
        val car = Car("open_window" to { _ ->
            hang?.let { it.complete(Unit); awaitCancellation() }
            """{"ok":true}"""
        })
        val scenario = RebuildScenario(model) {
            tools(car).let { if (ask) it.hook(AskFirst, ToolMatcher.toolName("mcp__car__open_window")) else it }
        }
        val thread = scenario.runtime.startThread()
        val running = async { runCatching { turn(thread) } }
        point.await()
        scenario.dieAndReopen()
        running.await()
        val log = scenario.log(thread.id)
        assertEquals(null, log.openSpan)
        val before = model.sent.size
        val next = scenario.runtime.resumeThread(thread.id).run("Did it work?")
        assertEquals(TurnStatus.COMPLETED, next.status)
        val request = model.sent[before].messages
        scenario.check(thread.id)
        return request
    }
}
