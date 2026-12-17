@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.minimal

import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MinimalAgentTest {
    @Test fun smallestHostRunsACompleteTurn() = runBlocking {
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.TextDelta("done"),
                ModelEvent.Completed,
            )
        }
        val runtime = MinimalAgent.build(model)
        try {
            val session = runtime.createSession()
            val events = session.startTurn(TurnInput.text("finish")).events.toList()
            assertTrue(events.first() is TurnEvent.TurnStarted)
            val result = (events.last() as TurnEvent.TurnCompleted).result
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertEquals("done", result.finalResponse)
            assertTrue(result.items.isNotEmpty())
        } finally {
            runtime.shutdown()
        }
    }
}
