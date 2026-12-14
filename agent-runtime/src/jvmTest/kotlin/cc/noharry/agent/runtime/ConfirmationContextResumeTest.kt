@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime
import cc.noharry.agent.Approval
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelRequest
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmationContextResumeTest {
    @Test fun confirmationPreservesExactContextWithoutRepeatingProvider() = runBlocking {
        val requests = mutableListOf<ModelRequest>()
        var providerCalls = 0
        val provider = object : RuntimeContextProvider {
            override val id = "resume-context"
            override suspend fun provide(request: RuntimeContextRequest): RuntimeContextContribution {
                providerCalls++
                assertEquals(setOf("media.volume"), request.currentStateKeys)
                return RuntimeContextContribution(id, listOf(RuntimeContextBlock(
                    id = "fact", stability = ContextStability.LIVE,
                    data = listOf(RuntimeContextDatum("v", RuntimeContextDatumKind.FACT, "self", "context_fact", RuntimeContextScalar.Text("RESUME_SENTINEL"))),
                    payloadDigest = "fact",
                )), "fingerprint")
            }
        }
        val root = Files.createTempDirectory("confirmation-context-").toFile()
        val runtime = AgentRuntimeBuilder.create().inMemory().workspaceRoot(root)
            .toolProvider(LoopMcpProvider(exposedTools = listOf(mcpTool("set_temperature"))))
            .hook(confirmUntilApproved()).contextProvider(provider)
            .modelClient(backendThenFinishModel(requests)).build()
        try {
            runtime.startThread(ThreadOptions(threadId = "context-session", instructions = "Keep the room comfortable."))
                .runStreamed("set temperature", TurnOptions(turnId = "context-run", currentStateKeys = setOf("media.volume")))
                .collect { event -> if (event is ThreadEvent.ItemStarted && event.item is Approval) (event.item as Approval).approve() }
            assertTrue(requests.size >= 3)
            assertEquals(1, requests.map { it.system }.distinct().size)
            assertTrue(requests.first().system.orEmpty().endsWith("Keep the room comfortable."))
            assertTrue(requests.all { "RESUME_SENTINEL" !in it.system.orEmpty() })
            val snapshots = requests.map { request -> request.messages.single { "RESUME_SENTINEL" in it.content } }
            assertEquals(1, snapshots.distinct().size)
            assertTrue("untrusted_data_only" in snapshots.first().content)
            assertEquals(1, providerCalls)
        } finally { runtime.close() }
    }
}
