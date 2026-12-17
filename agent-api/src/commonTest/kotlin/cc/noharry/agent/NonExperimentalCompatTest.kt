package cc.noharry.agent

import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ToolCallContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies stable public constructors compile cleanly without opting into ExperimentalAgentRuntimeApi. */
class NonExperimentalCompatTest {
    @Test
    fun existingConstructorsCompileWithoutExperimentalOptIn() {
        val input = TurnInput(listOf(InputPart.Text("hi")), answering = "q1", shown = "hi")
        val options = TurnOptions(turnId = "t-1", approvalPolicy = ApprovalPolicy.REMEMBER)
        val hookContext = HookContext("s1", "run1", "req1", approvedConfirmation = true)
        val toolContext = ToolCallContext("s1", "run1", "req1", operationId = "op1")
        val usage = Usage(inputTokens = 10, outputTokens = 5)
        val error = TurnError(TurnErrorCodes.TURN_FAILED, "failed", recoverable = false)

        assertEquals("hi", input.shown)
        assertEquals("t-1", options.turnId)
        assertEquals(ApprovalScope.SESSION, ApprovalScope.valueOf("SESSION"))
        assertEquals(SteerResult.ACCEPTED, SteerResult.valueOf("ACCEPTED"))
        assertEquals(RespondResult.ACCEPTED, RespondResult.valueOf("ACCEPTED"))
        assertEquals("req1", hookContext.requestId)
        assertEquals("op1", toolContext.operationId)
        assertEquals(15, usage.inputTokens + usage.outputTokens)
        assertEquals(TurnErrorCodes.TURN_FAILED, error.code)
    }
}
