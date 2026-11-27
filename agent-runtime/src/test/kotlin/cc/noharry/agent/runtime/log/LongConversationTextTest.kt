@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.model.ModelEvent
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.runners.Enclosed
import org.junit.runner.RunWith

/** Real turns containing automatically externalised input, output and facts remain usable and replayable. */
@RunWith(Enclosed::class)
class LongConversationTextTest {
    class OnMemory : Suite(false)
    class OnJdbc : Suite(true)

    abstract class Suite(private val stored: Boolean) {
        @Test fun longInputOutputAndFactsDoNotMakeTheConversationReadOnly() = runBlocking {
            val root = Files.createTempDirectory("long-conversation-").toFile()
            val input = "long input ".repeat(5_000)
            val output = "long answer ".repeat(5_000)
            val fact = "long fact ".repeat(5_000)
            val model = RecordingModel { index, _ ->
                if (index == 0) emitAll(ModelEvent.TextDelta(output), finish(output), ModelEvent.Completed)
                else emitAll(finish("still usable"), ModelEvent.Completed)
            }
            fun build(): AgentRuntime = AgentRuntimeBuilder.create().inMemory().model(model).apply {
                if (stored) storage(root).storageDriver(JdbcLogStorage.Factory())
            }.build()
            val runtime = build()
            try {
                val thread = runtime.startThread(ThreadOptions(threadId = "large"))
                val result = thread.run(input)
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertEquals(output, result.finalResponse)
                val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open(thread.id))
                log.append(FactRecord("probe", "large", body = obj("text" to fact)))
                log.flushNow()
                assertEquals(LogState.Open, log.state)
                assertEquals(input, model.sent.first().messages.first().content)
                assertEquals("still usable", thread.run("continue").finalResponse)
                assertTrue(thread.items().filterIsInstance<ThreadItem.AgentMessage>().any { it.text == output })
                if (stored) {
                    runtime.closeAndJoin()
                    val reopened = build()
                    try { assertTrue(reopened.resumeThread(thread.id).items().filterIsInstance<ThreadItem.AgentMessage>().any { it.text == output }) }
                    finally { reopened.closeAndJoin() }
                }
            } finally { runtime.closeAndJoin(); root.deleteRecursively() }
        }
    }
}
