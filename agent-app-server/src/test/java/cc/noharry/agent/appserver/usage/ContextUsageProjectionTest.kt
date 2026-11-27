@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.usage

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.appserver.protocol.TrajectoryRunGroup
import cc.noharry.agent.appserver.protocol.TrajectorySnapshot
import cc.noharry.agent.appserver.trajectory.projectCanonicalRecords
import cc.noharry.agent.appserver.trajectory.logicalTurnId
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.model.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** AUDIT PROBE: the context ring through the real log -> projector path, across runs and with a variant. */
class ContextUsageProjectionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun completedResponseWithoutUsageDoesNotFallBackToAnEarlierTurn() = runBlocking {
        val calls = AtomicInteger()
        val ref = ModelRef("openai", "m1")
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flow {
                if (calls.getAndIncrement() == 0) emit(ModelEvent.UsageDelta(inputTokens = 1000))
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().storage(temporary.newFolder()).model(model).build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = "t", model = ref))
            val groups = mutableListOf<TrajectoryRunGroup>()
            repeat(2) { index ->
                val turn = "turn$index"
                thread.run("hello $index", TurnOptions(turnId = turn))
                val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("t", turnId = turn))
                val run = events.first().logicalTurnId
                groups.add(0, TrajectoryRunGroup("t", run, startedAtEpochMillis = index.toLong(),
                    records = projectCanonicalRecords("t", run, events).records))
                val count = contextUsage(TrajectorySnapshot("t", groups.toList()), ref.wireValue(), 1_000_000L).inputTokens
                if (index == 0) assertEquals(1000L, count) else assertNull(count)
            }
        } finally { runtime.closeAndJoin() }
    }

    @Test fun latestRunInputThroughTheProjector() = runBlocking {
        val root = temporary.newFolder()
        val turn = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flow {
                emit(ModelEvent.UsageDelta(inputTokens = 1000 * turn.get()))
                emit(ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        val results = mutableListOf<String>()
        try {
            val refs = listOf(ModelRef("openai", "m1"), ModelRef("openai", "m1"), ModelRef("openai", "m1", "high"))
            val groups = mutableListOf<TrajectoryRunGroup>()
            refs.forEachIndexed { index, ref ->
                turn.set(index + 1)
                val thread = if (index == 0) runtime.startThread(ThreadOptions(threadId = "t")) else runtime.resumeThread("t")
                thread.run("hello $index", TurnOptions(turnId = "turn$index", model = ref))
                val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("t", turnId = "turn$index"))
                val headers = events.mapNotNull { (it.payload as? SessionEventPayload.RequestHeader)?.model }
                val runId = events.first().logicalTurnId
                val records = projectCanonicalRecords("t", runId, events).records
                groups.add(0, TrajectoryRunGroup("t", runId, startedAtEpochMillis = index.toLong(), records = records))
                val usage = contextUsage(TrajectorySnapshot("t", groups.toList()), ref.wireValue(), 1_000_000L)
                results += "turn$index ref=${ref.wireValue()} headersLogged=$headers ring=${usage.inputTokens} expected=${1000 * (index + 1)}"
            }
        } finally { runtime.closeAndJoin() }
        assertTrue(results.joinToString("\n"), results.all { line ->
            val ring = line.substringAfter("ring=").substringBefore(" "); val expected = line.substringAfter("expected=")
            ring == expected
        })
    }
}
