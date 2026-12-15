package cc.noharry.agent

import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ToolCallContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies existing public constructors compile cleanly without opting into ExperimentalAgentRuntimeApi. */
class NonExperimentalCompatTest {
    @Test
    fun existingConstructorsCompileWithoutExperimentalOptIn() {
        val delta = ThreadEvent.ItemDelta("1.1", "hello")
        val input = TurnInput(listOf(InputPart.Text("hi")), answering = "q1", shown = "hi")
        val steer = SteerOptions(requestId = "r1", answering = "q1", shown = "hi")
        val hookContext = HookContext("s1", "run1", "req1", approvedConfirmation = true)
        val toolContext = ToolCallContext("s1", "run1", "req1", operationId = "op1")
        val approval = object : Approval() {
            override val id: String = "a1"
            override val turnId: String = "t1"
            override val status: ItemStatus = ItemStatus.IN_PROGRESS
            override val expiresAt: Long? = null
            override val tool: String = "demo"
            override val arguments: String = "{}"
            override val domain: String = "tool:demo"
            override val reason: String = "confirm"
            override suspend fun approve(scope: ApprovalScope): RespondResult = RespondResult.ACCEPTED
            override suspend fun deny(reason: String?): RespondResult = RespondResult.ACCEPTED
        }

        assertEquals("hello", delta.text)
        assertEquals("hi", input.shown)
        assertEquals("r1", steer.requestId)
        assertEquals("req1", hookContext.requestId)
        assertEquals("op1", toolContext.operationId)
        assertEquals("demo", approval.tool)
    }
}
