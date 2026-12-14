@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StreamOrderRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun steeringBeforeAndAfterTheFirstDeltaKeepsLiveResultAndRestoredOrderAcrossTurns() = runBlocking {
        val root = temporary.newFolder()
        val model = OrderModel()
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "order"))
            for ((index, first) in listOf(true, false, true, false).withIndex()) {
                model.prepare(index, first)
                val running = async(Dispatchers.IO) { thread.runStreamed("turn $index", TurnOptions(turnId = "t$index")).toList() }
                try {
                    withTimeout(10_000) { model.entered.await() }
                    assertEquals(SteerResult.ACCEPTED, thread.steer("extra $index"))
                    model.release.complete(Unit)
                    val live = withTimeout(10_000) { running.await() }
                    val result = (live.last() as ThreadEvent.TurnCompleted).result
                    assertOrder(live, result, first)
                    assertEquals(result.items, thread.items().filter { it.turnId == result.turnId })
                    assertRecordedOrder(runtime, thread.id, result.turnId, first)
                } finally { running.cancelAndJoin() }
            }
            val before = thread.items()
            runtime.closeAndJoin()
            val reopened = AgentRuntimeBuilder.create().storage(root).buildStore()
            try { assertEquals(before, reopened.resumeThread("order").items()) } finally { reopened.closeAndJoin() }
        } finally { runtime.closeAndJoin() }
    }

    private fun assertOrder(events: List<ThreadEvent>, result: TurnResult, steeringFirst: Boolean) {
        val user = result.items.filterIsInstance<ThreadItem.UserMessage>().single { it.steer }
        val text = result.items.filterIsInstance<ThreadItem.AgentMessage>().single { it.text.startsWith("Checking") }
        val live = events.filterIsInstance<ThreadEvent.ItemStarted>().map { it.item.id }
        assertEquals(steeringFirst, live.indexOf(user.id) < live.indexOf(text.id))
        val kept = result.items.map { it.id }
        assertEquals(steeringFirst, kept.indexOf(user.id) < kept.indexOf(text.id))
    }

    private suspend fun assertRecordedOrder(runtime: AgentRuntime, thread: String, turn: String, steeringFirst: Boolean) {
        val records = runtime.diagnostics.querySessionEvents(SessionEventQuery(thread, turnId = turn))
        val block = records.mapNotNull { it.payload as? SessionEventPayload.ModelBlock }.single { it.text?.startsWith("Checking") == true }
        val receipt = records.single { it.payload is SessionEventPayload.InputReceived }
        assertNotNull(block.startedAfter)
        assertEquals(steeringFirst, block.startedAfter!! >= receipt.seq)
        val consumed = records.single { it.payload is SessionEventPayload.InputConsumed }
        val finish = records.single { (it.payload as? SessionEventPayload.ToolResult)?.name == "finish" }
        assertTrue("Model completion consumes its input before finish executes", consumed.seq < finish.seq)
    }
}

private class OrderModel : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
    var entered = CompletableDeferred<Unit>()
    var release = CompletableDeferred<Unit>()
    private var steeringFirst = false
    private var index = 0
    private var calls = 0

    fun prepare(index: Int, steeringFirst: Boolean) {
        this.index = index; this.steeringFirst = steeringFirst; calls = 0
        entered = CompletableDeferred(); release = CompletableDeferred()
    }

    override fun complete(request: ModelRequest) = flow {
        if (calls++ == 0) {
            if (!steeringFirst) emit(ModelEvent.TextDelta("Checking $index."))
            entered.complete(Unit)
            release.await()
            if (steeringFirst) emit(ModelEvent.TextDelta("Checking $index."))
            emit(ModelEvent.ToolCall("search-$index", "search_tools", """{"query":"nothing"}"""))
        } else emit(ModelEvent.ToolCall("finish-$index", "finish", """{"response":"done $index","outcome":"success"}"""))
        emit(ModelEvent.Completed)
    }
}
