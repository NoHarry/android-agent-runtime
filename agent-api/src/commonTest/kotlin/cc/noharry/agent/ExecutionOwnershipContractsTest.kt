@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.SessionRunConflictPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ExecutionOwnershipContractsTest {
    @Test
    fun turnHandleValidatesFields() {
        val handle = TurnHandle(threadId = "th-1", turnId = "turn-1", executionId = "exec-1", generation = 0L)
        assertEquals("th-1", handle.threadId)
        assertEquals("turn-1", handle.turnId)
        assertEquals("exec-1", handle.executionId)
        assertEquals(0L, handle.generation)
        assertFailsWith<IllegalArgumentException> { TurnHandle(" ", "t", "e", 0L) }
        assertFailsWith<IllegalArgumentException> { TurnHandle("th", "", "e", 0L) }
        assertFailsWith<IllegalArgumentException> { TurnHandle("th", "t", " ", 0L) }
        assertFailsWith<IllegalArgumentException> { TurnHandle("th", "t", "e", -1L) }
    }

    @Test
    fun turnStartedAndSteerOptionsPreserveBackwardCompatibleConstructors() {
        val twoArg = ThreadEvent.TurnStarted("th-1", "turn-1")
        assertNull(twoArg.handle)
        val handle = TurnHandle("th-1", "turn-1", "exec-1", 2L)
        val threeArg = ThreadEvent.TurnStarted("th-1", "turn-1", handle)
        assertEquals(handle, threeArg.handle)

        val legacySteer = SteerOptions("req-1", "q-1", "shown")
        assertNull(legacySteer.expectedTurnId)
        assertNull(legacySteer.expectedHandle)
        val fencedSteer = SteerOptions(expectedTurnId = "turn-1", expectedHandle = handle)
        assertEquals("turn-1", fencedSteer.expectedTurnId)
        assertEquals(handle, fencedSteer.expectedHandle)
        assertFailsWith<IllegalArgumentException> { SteerOptions(expectedTurnId = "  ") }
    }

    @Test
    fun recordedTurnAndEnumsExposeWave2Surface() {
        val legacy = RecordedTurn("hi", "ok", "host", null, TurnStatus.COMPLETED, null, "t-1", emptyList())
        assertNull(legacy.expectedGeneration)
        val fenced = RecordedTurn("hi", "ok", "host", expectedGeneration = 3L)
        assertEquals(3L, fenced.expectedGeneration)
        assertFailsWith<IllegalArgumentException> { RecordedTurn("hi", "ok", "host", expectedGeneration = -1L) }

        assertEquals(SessionRunConflictPolicy.REPLACE_LATEST, SessionRunConflictPolicy.valueOf("REPLACE_LATEST"))
        assertEquals(SteerResult.TURN_MISMATCH, SteerResult.valueOf("TURN_MISMATCH"))
        assertEquals("TURN_SUPERSEDED", TurnErrorCodes.TURN_SUPERSEDED)
        assertEquals("GENERATION_MISMATCH", TurnErrorCodes.GENERATION_MISMATCH)
    }

    @Test
    fun agentThreadDefaultMethodsAllowMinimalImplementations() {
        val fake = object : AgentThread {
            override val id: String = "fake"
            override suspend fun run(input: TurnInput, options: TurnOptions): TurnResult = error("unused")
            override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> = emptyFlow()
            override suspend fun steer(text: String, options: SteerOptions): SteerResult = SteerResult.NOT_RUNNING
            override suspend fun interrupt() = Unit
            override suspend fun status(): ThreadStatus = ThreadStatus.IDLE
            override suspend fun pendingRequests(): List<PendingRequest> = emptyList()
            override suspend fun items(afterTurnId: String?): List<ThreadItem> = emptyList()
        }
        assertEquals(0L, fake.generation)
        assertFalse(fake.id.isBlank())
    }
}
