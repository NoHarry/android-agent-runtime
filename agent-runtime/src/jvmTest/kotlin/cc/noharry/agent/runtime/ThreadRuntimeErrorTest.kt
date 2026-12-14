package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalAgentRuntimeApi::class, InternalAgentRuntimeApi::class)
class ThreadRuntimeErrorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aMissingRuntimeClassIsAFailedLoggedTurnAndSurvivesReopening() = runBlocking {
        val root = temporary.newFolder()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flow<ModelEvent> { throw NoClassDefFoundError("example/Missing") }
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).model(model).build()
        try {
            val result = runtime.startThread(ThreadOptions(threadId = "thread")).run("hello", TurnOptions(turnId = "turn"))
            assertEquals(TurnStatus.FAILED, result.status)
            assertEquals("RUNTIME_ERROR", result.error?.code)
            assertEquals("NoClassDefFoundError: example/Missing", result.error?.message)
        } finally { runtime.closeAndJoin() }
        val reopened = AgentRuntimeBuilder.create().storage(root).buildStore()
        try {
            val terminal = reopened.diagnostics.querySessionEvents(SessionEventQuery("thread"))
                .mapNotNull { it.payload as? SessionEventPayload.RunFinished }.single()
            assertEquals("FAILED", terminal.status)
            assertEquals("RUNTIME_ERROR", terminal.error?.code)
        } finally { reopened.closeAndJoin() }
    }
}
