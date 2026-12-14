package cc.noharry.agent.policy

import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class CommonPolicyEngineTest {
    private val defaultContext = PolicyContext(
        sessionId = "session-common",
        runId = "run-common",
        requestId = "req-common",
    )

    @Test
    fun allowAllPermitsCallsWhenNoRulesAreRegistered() {
        val decision = PolicyEngine.allowAll().evaluate(
            PolicyAction.Call("read_file", buildJsonObject { put("path", "/workspace/a.txt") }, "NATIVE_READ"),
            defaultContext,
        )
        assertEquals(PolicyDecision.Allow, decision)
    }

    @Test
    fun denyShortCircuitsBeforeConfirmationAndAllow() {
        var thirdRuleCalled = false
        val engine = PolicyEngine(
            listOf(
                PolicyRule { _, _ -> PolicyDecision.RequireConfirmation("needs review", "Confirm?") },
                PolicyRule { _, _ -> PolicyDecision.Deny(reason = "blocked by rule") },
                PolicyRule { _, _ ->
                    thirdRuleCalled = true
                    PolicyDecision.Allow
                },
            ),
        )

        val decision = engine.evaluate(
            PolicyAction.Call("mcp__srv__delete", buildJsonObject { put("id", "42") }, "BACKEND"),
            defaultContext,
        )
        val denied = assertIs<PolicyDecision.Deny>(decision)
        assertEquals(RuntimeErrorCode.POLICY_DENIED.wireCode, denied.code)
        assertEquals("blocked by rule", denied.reason)
        assertEquals(false, thirdRuleCalled)
    }

    @Test
    fun firstConfirmationRuleWinsWhenNoRuleDenies() {
        val seenNames = mutableListOf<String>()
        val engine = PolicyEngine(
            listOf(
                PolicyRule { action, _ ->
                    seenNames += (action as PolicyAction.Call).toolName
                    PolicyDecision.Allow
                },
                PolicyRule { _, ctx ->
                    PolicyDecision.RequireConfirmation("first-${ctx.sessionId}", "First prompt?")
                },
                PolicyRule { _, _ ->
                    PolicyDecision.RequireConfirmation("second", "Second prompt?")
                },
            ),
        )

        val decision = engine.evaluate(
            PolicyAction.Call("write_file", buildJsonObject { put("path", "/workspace/out.txt") }, "NATIVE_WRITE"),
            defaultContext,
        )
        val confirm = assertIs<PolicyDecision.RequireConfirmation>(decision)
        assertEquals("first-session-common", confirm.reason)
        assertEquals("First prompt?", confirm.prompt)
        assertEquals(listOf("write_file"), seenNames)
    }
}
