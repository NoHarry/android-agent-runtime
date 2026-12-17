package cc.noharry.agent.kit.coding

import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CodingHarnessTest {
    @Test
    fun rejectedEditKeyedByRoundAndCallIdCannotPromoteOnSameKey() {
        val ledger = ExecutionEvidenceLedger()
        assertFalse(ledger.recordMutationAttempt(round = 1, callId = "c1", path = "src/App.kt", toolName = "edit_file", succeeded = false, failureReason = "patch mismatch"))
        // Same (round, callId) must never promote the failed write.
        assertFalse(ledger.recordMutationAttempt(round = 1, callId = "c1", path = "src/App.kt", toolName = "edit_file", succeeded = true))
        assertEquals(0L, ledger.snapshot().mutationSeq)
        assertEquals(1, ledger.snapshot().rejectedEdits.size)

        // Fresh round with same callId succeeds cleanly while preserving historical rejection.
        assertTrue(ledger.recordMutationAttempt(round = 2, callId = "c1", path = "src/App.kt", toolName = "edit_file", succeeded = true))
        val snap = ledger.snapshot()
        assertEquals(1L, snap.mutationSeq)
        assertEquals(1, snap.verifiedMutations.size)
        assertEquals(1, snap.rejectedEdits.size)
        assertTrue(snap.needsVerification)
    }

    @Test
    fun subsequentWriteInvalidatesVerificationAndNonVerifyingCommandsDoNotClear() {
        val ledger = ExecutionEvidenceLedger()
        ledger.recordMutationAttempt(1, "c1", "src/A.kt", "write_file", succeeded = true)
        assertFalse(ledger.recordVerificationCheck(1, "c2", "git status", passed = true, exitCode = 0).countsAsVerification)
        assertFalse(ledger.recordVerificationCheck(1, "c3", "pytest | tail -n 5", passed = true, exitCode = 0).countsAsVerification)
        assertFalse(ledger.recordVerificationCheck(1, "c4", "pytest || true", passed = true, exitCode = 0).countsAsVerification)
        assertTrue(ledger.snapshot().needsVerification)

        assertTrue(ledger.recordVerificationCheck(2, "c5", "pytest tests/", passed = true, exitCode = 0).countsAsVerification)
        assertFalse(ledger.snapshot().needsVerification)

        // Subsequent write invalidates previous verification.
        ledger.recordMutationAttempt(3, "c6", "src/B.kt", "edit_file", succeeded = true)
        assertTrue(ledger.snapshot().needsVerification)
    }

    @Test
    fun runningBackgroundProcessBlocksUntilVerifiedTermination() = runTest {
        val ledger = ExecutionEvidenceLedger()
        val hook = CodingVerificationHook(ledger, VerificationReservePolicy(maxChallengesPerTurn = 1, rejectAfterChallengeExhausted = true))
        ledger.recordProcessStarted("proc-1", "python3 server.py")
        assertFalse(ledger.recordProcessTerminated("proc-1", terminationVerified = false))

        val ctx = CompletionCheckContext(SessionId("s1"), TurnId("t1"), round = 1, proposedResponse = "Done", toolCallCount = 1, hasUnresolvedObligations = false, remainingBudgetMillis = 120_000L)
        assertIs<CompletionDecision.Challenge>(hook.check(ctx))
        assertIs<CompletionDecision.Reject>(hook.check(ctx))

        assertTrue(ledger.recordProcessTerminated("proc-1", exitCode = 0, terminationVerified = true))
        assertEquals(CompletionDecision.Allow, hook.check(ctx))
    }

    @Test
    fun verificationHookObeysKernelPrecedenceAndReserveWindow() = runTest {
        val ledger = ExecutionEvidenceLedger()
        ledger.recordMutationAttempt(1, "c1", "src/Main.kt", "edit_file", succeeded = true)
        val hook = CodingVerificationHook(ledger, totalBudgetMillis = 600_000L, maxRounds = 5)
        val base = CompletionCheckContext(SessionId("s1"), TurnId("t1"), round = 1, proposedResponse = "Done", toolCallCount = 1, hasUnresolvedObligations = false, remainingBudgetMillis = 50_000L)

        // Kernel unresolved obligations, expired deadlines, and final round always take precedence.
        assertEquals(CompletionDecision.Allow, hook.check(base.copy(hasUnresolvedObligations = true)))
        assertEquals(CompletionDecision.Allow, hook.check(base.copy(remainingBudgetMillis = 0L)))
        assertEquals(CompletionDecision.Allow, hook.check(base.copy(round = 4)))

        // 10% of 600s = 60s > 45s reserve -> 50s remaining is inside reserve window.
        val advice = hook.evaluateReserve(remainingBudgetMillis = 50_000L)
        assertTrue(advice.inReserveWindow)
        assertTrue(advice.shouldStopExploration)
        assertEquals(60_000L, advice.reserveMillis)
        assertNotNull(advice.promptHint)

        val challenge = assertIs<CompletionDecision.Challenge>(hook.check(base))
        assertTrue("reserve" in challenge.promptHint.lowercase())
    }

    @Test
    fun shellProcessTrackerAdaptsYieldBackoffAndDeduplicatesPagination() {
        val ledger = ExecutionEvidenceLedger()
        ledger.recordMutationAttempt(1, "w1", "src/Lib.kt", "write_file", succeeded = true)
        val tracker = ShellProcessTracker()
        assertEquals(30_000L, tracker.recommendedInitialYieldMs("./gradlew :agent-kit:jvmTest"))
        assertEquals(15_000L, tracker.recommendedInitialYieldMs("pytest -q"))
        assertEquals(3_000L, tracker.recommendedInitialYieldMs("ls -la"))

        val started = tracker.onProcessStarted("p1", "pytest -q", running = true, ledger = ledger)
        assertEquals(1_000L, started.recommendedWaitMs)
        assertEquals(setOf("p1"), tracker.activeRunningProcessIds())

        assertEquals(1_000L, tracker.onProcessPolled("p1", running = true, outputOffset = 0L, outputLength = 50, ledger = ledger).recommendedWaitMs)
        assertEquals(2_000L, tracker.onProcessPolled("p1", running = true, outputOffset = 50L, outputLength = 50, ledger = ledger).recommendedWaitMs)
        assertEquals(5_000L, tracker.onProcessPolled("p1", running = true, outputOffset = 100L, outputLength = 50, ledger = ledger).recommendedWaitMs)
        assertEquals(10_000L, tracker.onProcessPolled("p1", running = true, outputOffset = 150L, outputLength = 50, ledger = ledger).recommendedWaitMs)
        assertEquals(10_000L, tracker.onProcessPolled("p1", running = true, outputOffset = 200L, outputLength = 50, ledger = ledger).recommendedWaitMs)

        val done = tracker.onProcessPolled("p1", running = false, outputOffset = 250L, outputLength = 40, exitCode = 0, ledger = ledger)
        assertTrue(done.terminalTransition)
        assertFalse(ledger.snapshot().needsVerification)

        // Paginating already-completed output must never double-emit receipts.
        val repage = tracker.onProcessPolled("p1", running = false, outputOffset = 250L, outputLength = 40, exitCode = 0, workspaceMutated = true, ledger = ledger)
        assertFalse(repage.terminalTransition)
        assertTrue(repage.isDuplicatePage)
        assertEquals(1L, ledger.snapshot().mutationSeq)
    }

    @Test
    fun toolSchemaHintsCoercesLosslesslyAndReportsFieldHints() {
        val schema = """
            {
              "type": "object",
              "required": ["count", "enabled", "mode"],
              "additionalProperties": false,
              "properties": {
                "count": {"type": "integer"},
                "ratio": {"type": "number"},
                "enabled": {"type": "boolean"},
                "mode": {"type": "string", "enum": ["fast", "strict"]}
              }
            }
        """.trimIndent()

        val valid = assertIs<ToolSchemaCheckResult.Valid>(
            ToolSchemaHints.validateAndCoerce(schema, """{"count":"42","ratio":"1.5","enabled":"TRUE","mode":"fast"}"""),
        )
        val obj = Json.parseToJsonElement(valid.coercedArgumentsJson).jsonObject
        assertEquals(42L, obj["count"]!!.jsonPrimitive.long)
        assertEquals(1.5, obj["ratio"]!!.jsonPrimitive.double)
        assertTrue(obj["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(3, valid.coercionsApplied.size)

        val invalid = assertIs<ToolSchemaCheckResult.Invalid>(
            ToolSchemaHints.validateAndCoerce(schema, """{"count":"42.5","enabled":"yes","mode":"turbo","raito":1}"""),
        )
        assertEquals("SCHEMA_VALIDATION_FAILED", invalid.code)
        assertTrue(invalid.hints.any { it.path == "$.count" })
        assertTrue(invalid.hints.any { it.path == "$.enabled" })
        assertTrue(invalid.hints.any { it.path == "$.mode" && "fast" in it.suggestion })
        assertTrue(invalid.hints.any { it.path == "$.raito" && "ratio" in it.suggestion })
    }

    @Test
    fun nonVerifyingProbeExitOneDoesNotTripLastCheckFailed() = runTest {
        val ledger = ExecutionEvidenceLedger()
        val tracker = ShellProcessTracker()
        val hook = CodingVerificationHook(ledger)
        ledger.recordMutationAttempt(1, "w1", "src/App.kt", "edit_file", succeeded = true)
        assertTrue(ledger.recordVerificationCheck(2, "v1", "pytest -q", passed = true, exitCode = 0).countsAsVerification)
        assertFalse(ledger.snapshot().hasBlockingIssues)

        // Read-only rg/grep exiting 1 (no matches) after passing pytest must NOT trip lastCheckFailed.
        tracker.onProcessStarted("probe-1", "rg missing_symbol src/", running = false, round = 3, callId = "p1", exitCode = 1, ledger = ledger)
        assertFalse(ledger.snapshot().lastCheckFailed)
        assertFalse(ledger.snapshot().needsVerification)
        val ctx = CompletionCheckContext(SessionId("s1"), TurnId("t1"), round = 3, proposedResponse = "Done", toolCallCount = 3, hasUnresolvedObligations = false)
        assertEquals(CompletionDecision.Allow, hook.check(ctx))
    }

    @Test
    fun toolSchemaHintsPreservesUnionTypesAndRejectsUnsafeDoubleIntegers() {
        val schema = """
            {
              "type": "object",
              "properties": {
                "id": {"type": ["string", "integer"]},
                "count": {"type": "integer"}
              }
            }
        """.trimIndent()
        val valid = assertIs<ToolSchemaCheckResult.Valid>(
            ToolSchemaHints.validateAndCoerce(schema, """{"id":"42","count":10.0}"""),
        )
        val obj = Json.parseToJsonElement(valid.coercedArgumentsJson).jsonObject
        assertTrue(obj["id"]!!.jsonPrimitive.isString)
        assertEquals("42", obj["id"]!!.jsonPrimitive.content)
        assertEquals(10L, obj["count"]!!.jsonPrimitive.long)
        assertEquals(1, valid.coercionsApplied.size)

        // 1e19 exceeds IEEE-754 exact safe integer range (±2^53) and must be rejected instead of saturating.
        val unsafe = assertIs<ToolSchemaCheckResult.Invalid>(
            ToolSchemaHints.validateAndCoerce(schema, """{"id":"42","count":1e19}"""),
        )
        assertTrue(unsafe.hints.any { it.path == "$.count" })
    }
}
