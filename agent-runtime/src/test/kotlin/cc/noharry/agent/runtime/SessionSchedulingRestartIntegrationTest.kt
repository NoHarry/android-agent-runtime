@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.spi.reliability.*
import cc.noharry.agent.runtime.log.AskFirst
import cc.noharry.agent.runtime.log.Car
import cc.noharry.agent.runtime.log.RebuildScenario
import cc.noharry.agent.runtime.log.RecordingModel
import cc.noharry.agent.runtime.log.emitAll
import cc.noharry.agent.runtime.log.finish
import cc.noharry.agent.runtime.reliability.RunRecords
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.ToolMatcher
import cc.noharry.agent.spi.model.ModelEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test

class SessionSchedulingRestartIntegrationTest {
    /**
     * A turn the process died in while it waited for an approval (`docs/design/log-as-source-detail.md` 4.1): its span is
     * ended by repair when the thread's log loads, the approval does not survive, and the thread's next turn runs fresh,
     * without replaying the cut one's work.
     */
    @Test fun anAbandonedWaitingAttemptIsCancelledWithoutReplayingItsWork() = runSchedulingTest {
        val asked = CompletableDeferred<Unit>()
        val model = RecordingModel { index, _ ->
            if (index == 0) emitAll(ModelEvent.ToolCall("c1", "mcp__car__open_window", "{}"), ModelEvent.Completed)
            else emitAll(finish("fresh"), ModelEvent.Completed)
        }
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val car = Car("open_window" to { _ -> opened.incrementAndGet(); """{"ok":true}""" })
        val scenario = RebuildScenario(model) { tools(car).hook(AskFirst, ToolMatcher.toolName("mcp__car__open_window")) }
        val thread = scenario.runtime.startThread(ThreadOptions(threadId = SESSION_A))
        val running = async {
            runCatching {
                thread.runStreamed("old request", TurnOptions(turnId = "old")).collect { event ->
                    if (event is ThreadEvent.ItemStarted && event.item is Approval) asked.complete(Unit)
                }
            }
        }
        asked.await()
        val old = checkNotNull((scenario.runtime as DefaultThreadRuntime).reads.execution(scenario.log(SESSION_A), "old"))
        scenario.dieAndReopen()
        running.await()

        val resumed = scenario.runtime.resumeThread(SESSION_A)
        assertTrue(resumed.pendingRequests().isEmpty())
        assertEquals("fresh", resumed.run("fresh request", TurnOptions(turnId = "new")).finalResponse)
        assertEquals(2, model.sent.size)
        assertEquals("fresh request", model.sent[1].messages.last { it.role == "user" }.content)
        val cut = checkNotNull(RunRecords.span(scenario.log(SESSION_A), old))
        assertEquals(RuntimeRunStatus.CANCELLED, RunRecords.status(cut))
        assertEquals("PROCESS_ENDED", RunRecords.result(cut)?.errorCode)
        // Its span was ended by repair: a host repeating its id runs it again rather than being given this end.
        assertTrue(scenario.log(SESSION_A).read(cc.noharry.agent.runtime.log.projections.ItemsProjection) { it.turn("old")?.recovered } == true)
        assertEquals("the waiting call never ran", 0, opened.get())
    }
}
