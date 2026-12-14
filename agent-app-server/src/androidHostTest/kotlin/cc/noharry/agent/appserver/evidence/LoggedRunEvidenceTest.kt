@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.evidence

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.appserver.session.TranscriptProjection
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LoggedRunEvidenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun evidenceAndReplayAreIdenticalAfterTheWriterClosesAndTheStoreReopens() = runBlocking {
        val root = temporary.newFolder()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.ToolCall("finish", "finish", """{"response":"Finished"}"""), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).model(model).build()
        val before = try {
            runtime.startThread(ThreadOptions(threadId = "thread")).run("hello", TurnOptions(turnId = "turn"))
            requireNotNull(readLoggedRunEvidence(runtime, "thread", "turn"))
        } finally { runtime.closeAndJoin() }
        val reopened = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore()
        try {
            val after = requireNotNull(readLoggedRunEvidence(reopened, "thread", "turn"))
            assertEquals(before, after)
            assertEquals("Finished", after.finalResponse)
            assertEquals("COMPLETED", after.finalStatus)
            assertEquals(1, after.tools.count { it.toolName == "finish" && it.publicFinished })
            assertEquals(RunReplayVerifier.verify(before), RunReplayVerifier.verify(after))
            assertTrue(RunReplayVerifier.verify(after).passed)
            assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".json") })
        } finally { reopened.closeAndJoin() }
    }
}
