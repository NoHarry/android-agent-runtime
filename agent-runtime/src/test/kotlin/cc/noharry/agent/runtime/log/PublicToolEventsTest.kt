@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.spi.AgentEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Tool-call contexts retain Flow emission, backpressure, cancellation and the identity of their event buffer. */
class PublicToolEventsTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    @Test
    fun anExecOutputWaitsForTheCollectorAndCancellingItCancelsTheBody() = runBlocking {
        val collecting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val afterOutput = CompletableDeferred<Unit>()
        val bodyStopped = CompletableDeferred<Unit>()
        val collection = async {
            flow<AgentEvent> {
                val buffer = NativePublicEventBuffer("parent", DefaultTraceRedactor, { emit(it) })
                buffer.inToolContext(CoroutineName("tool")) {
                    try {
                        buffer.recordExecOutput("one")
                        afterOutput.complete(Unit)
                    } finally { bodyStopped.complete(Unit) }
                }
            }.collect {
                collecting.complete(Unit)
                release.await()
            }
        }
        collecting.await()
        assertFalse("the body waits until the collector accepted its event", afterOutput.isCompleted)
        collection.cancelAndJoin()
        assertTrue("collector cancellation reaches the tool", bodyStopped.isCompleted)
        assertFalse(afterOutput.isCompleted)
    }

    @Test
    fun aNestedRuntimeDoesNotForwardItsEventsToTheParentsBuffer() = runBlocking {
        val parentEvents = ArrayList<String>()
        val childEvents = ArrayList<String>()
        flow<AgentEvent> {
            val parent = NativePublicEventBuffer("parent", DefaultTraceRedactor, { emit(it) })
            parent.inToolContext(CoroutineName("parent-tool")) {
                flow<AgentEvent> {
                    val child = NativePublicEventBuffer("child", DefaultTraceRedactor, { emit(it) })
                    child.inToolContext(CoroutineName("child-tool")) { child.recordExecOutput("child output") }
                }.collect { childEvents += (it as AgentEvent.ExecOutputDelta).text }
                parent.recordExecOutput("parent output")
            }
        }.collect { parentEvents += (it as AgentEvent.ExecOutputDelta).text }
        assertEquals(listOf("child output"), childEvents)
        assertEquals(listOf("parent output"), parentEvents)
    }

    @Test
    fun nestedBodiesOfTheSameBufferEmitInOrderOnce() = runBlocking {
        val events = ArrayList<String>()
        flow<AgentEvent> {
            val buffer = NativePublicEventBuffer("parent", DefaultTraceRedactor, { emit(it) })
            buffer.inToolContext(CoroutineName("outer")) {
                buffer.recordExecOutput("one")
                buffer.inToolContext(CoroutineName("inner")) { buffer.recordExecOutput("two") }
                buffer.recordExecOutput("three")
            }
            assertEquals(3, buffer.snapshot().size)
        }.collect { events += (it as AgentEvent.ExecOutputDelta).text }
        assertEquals(listOf("one", "two", "three"), events)
    }
}
