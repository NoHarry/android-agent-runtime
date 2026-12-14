@file:OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.mcp

import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRuntimeCloseableRegistrationTest {
    private val stubModel = object : ModelClient {
        override fun complete(request: ModelRequest): Flow<ModelEvent> = emptyFlow()
    }

    @Test
    fun registerCloseablePreservesDefaultThreadRuntimeAndClosesResourcesOnce() = runBlocking {
        val firstCloses = AtomicInteger()
        val throwingCloses = AtomicInteger()
        val lastCloses = AtomicInteger()

        val runtime = AgentRuntimeBuilder.create()
            .inMemory()
            .model(stubModel)
            .registerCloseable(AutoCloseable { firstCloses.incrementAndGet() })
            .registerCloseable(AutoCloseable {
                throwingCloses.incrementAndGet()
                throw IllegalStateException("simulated close failure")
            })
            .registerCloseable(AutoCloseable { lastCloses.incrementAndGet() })
            .build()

        assertTrue("Runtime must preserve concrete DefaultThreadRuntime identity", runtime is DefaultThreadRuntime)
        assertEquals(0, firstCloses.get())
        assertEquals(0, lastCloses.get())

        runtime.close()
        runtime.close()
        runtime.closeAndJoin()

        assertEquals(1, firstCloses.get())
        assertEquals(1, throwingCloses.get())
        assertEquals(1, lastCloses.get())
    }

    @Test
    fun registerCloseableClosesResourcesWhenBuildFails() {
        val preValidationCloses = AtomicInteger()
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeBuilder.create()
                .inMemory()
                .registerCloseable(AutoCloseable { preValidationCloses.incrementAndGet() })
                .build()
        }
        assertEquals(1, preValidationCloses.get())

        val engineFailureCloses = AtomicInteger()
        assertThrows(Exception::class.java) {
            AgentRuntimeBuilder.create()
                .inMemory()
                .model(stubModel)
                .policyConfigJson("{not-valid-json")
                .registerCloseable(AutoCloseable { engineFailureCloses.incrementAndGet() })
                .build()
        }
        assertEquals(1, engineFailureCloses.get())
    }
}
