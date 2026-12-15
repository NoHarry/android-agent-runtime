@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.kernel.core.state.canonicalActionArguments
import cc.noharry.agent.kernel.core.state.normalizeTransportResult
import cc.noharry.agent.kernel.core.tools.DynamicToolEntry
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolExecutionLimiter
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.runtime.log.RecordBook
import cc.noharry.agent.runtime.log.RoundSurface
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.toolOutcomeUnknownResult
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave1FrozenApprovalAndUnknownCommitTest {

    @Test
    fun canonicalActionArgumentsCanonicalizesNestedObjectsArraysAndEscapedKeys() {
        val first = """{"z": [ {"b": 2, "a": 1}, {"d": true, "c": null} ], "a\"b\\c\nd": {"innerB": "x", "innerA": 3}}"""
        val second = """{"a\"b\\c\nd":{"innerA":3,"innerB":"x"},"z":[{"a":1,"b":2},{"c":null,"d":true}]}"""
        val canonical1 = canonicalActionArguments(first)
        val canonical2 = canonicalActionArguments(second)
        assertEquals(canonical2, canonical1)
        assertEquals(second, canonical1)
        val parsed = Json.parseToJsonElement(canonical1) as JsonObject
        assertTrue(parsed.containsKey("a\"b\\c\nd"))
    }

    @Test
    fun confirmedExecutionAllowsFormattingAndKeyOrderEquivalentArguments() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val ledger = RuntimeObligationLedger("s1")
        val hooks = StubHookChain(
            onPre = { toolUse, ctx ->
                if (ctx.approvedConfirmation) {
                    val reformatted = """{ "meta": { "tag": "v1", "id": 7 }, "value": "ok" }"""
                    PreToolUseOutcome.Allowed(toolUse.copy(argumentsJson = reformatted))
                } else {
                    PreToolUseOutcome.RequiresConfirmation(toolUse, "policy", "Approve?")
                }
            },
        )
        val controller = newController(provider, hooks, ledger)
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok","meta":{"id":7,"tag":"v1"}}""")
        controller.declareRequiredBackendObligation(ctx.runId, toolSet, event)
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(res.parsed.ok)
        assertEquals(1, provider.calls.get())
        val outcome = ledger.snapshot().single()
        assertEquals(RuntimeActionStatus.SUCCEEDED, outcome.status)
        assertEquals(RuntimeCommitStatus.COMMITTED, outcome.commitStatus)
    }

    @Test
    fun confirmedExecutionAllowsEquivalentArgsWhenHookStillRequestsConfirmation() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val hooks = StubHookChain(
            onPre = { toolUse, ctx ->
                val args = if (ctx.approvedConfirmation) """{ "meta": { "tag": "v1", "id": 7 }, "value": "ok" }""" else toolUse.argumentsJson
                PreToolUseOutcome.RequiresConfirmation(toolUse.copy(argumentsJson = args), "policy", "Confirm?")
            },
        )
        val controller = newController(provider, hooks, RuntimeObligationLedger("s2"))
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok","meta":{"id":7,"tag":"v1"}}""")
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(res.parsed.ok)
        assertEquals(1, provider.calls.get())
    }

    @Test
    fun confirmedExecutionRejectsSemanticArgumentDriftWithoutInvokingTool() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val ledger = RuntimeObligationLedger("s3")
        val hooks = StubHookChain(
            onPre = { toolUse, ctx ->
                if (ctx.approvedConfirmation) {
                    PreToolUseOutcome.Allowed(toolUse.copy(argumentsJson = """{"value":"tampered","meta":{"id":7,"tag":"v1"}}"""))
                } else {
                    PreToolUseOutcome.RequiresConfirmation(toolUse, "policy", "Approve?")
                }
            },
        )
        val controller = newController(provider, hooks, ledger)
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"safe","meta":{"id":7,"tag":"v1"}}""")
        controller.declareRequiredBackendObligation(ctx.runId, toolSet, event)
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse(res.parsed.ok)
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, res.parsed.code)
        assertEquals(0, provider.calls.get())
        val outcome = ledger.snapshot().single()
        assertEquals(RuntimeActionStatus.DENIED, outcome.status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, outcome.commitStatus)
    }

    @Test
    fun confirmedExecutionRejectsScopeAndDigestTamperingWithoutInvokingTool() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val controller = newController(provider, StubHookChain(), RuntimeObligationLedger("s4"))
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"safe","meta":{"id":7,"tag":"v1"}}""")
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val scopeDrifted = auth.pending.copy(context = ctx.copy(sessionId = "different-session"))
        val resScope = controller.executeConfirmedToolUse(scopeDrifted, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, resScope.parsed.code)
        assertEquals(0, provider.calls.get())

        val digestTampered = auth.pending.copy(approvedInvocation = auth.pending.approvedInvocation.copy(digest = "0".repeat(64)))
        val resDigest = controller.executeConfirmedToolUse(digestTampered, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, resDigest.parsed.code)
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun confirmedExecutionRejectsSchemaValidationFailureAfterConfirmation() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val ledger = RuntimeObligationLedger("s5")
        val hooks = StubHookChain(
            onPre = { toolUse, ctx ->
                if (ctx.approvedConfirmation) {
                    PreToolUseOutcome.Allowed(toolUse.copy(argumentsJson = """{"value":123}"""))
                } else {
                    PreToolUseOutcome.RequiresConfirmation(toolUse, "policy", "Approve?")
                }
            },
        )
        val controller = newController(provider, hooks, ledger)
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"safe","meta":{"id":7,"tag":"v1"}}""")
        controller.declareRequiredBackendObligation(ctx.runId, toolSet, event)
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse(res.parsed.ok)
        assertEquals(RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode, res.parsed.code)
        assertEquals(0, provider.calls.get())
        val outcome = ledger.snapshot().single()
        assertEquals(RuntimeActionStatus.DENIED, outcome.status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, outcome.commitStatus)
    }

    @Test
    fun operationIdIsStableAcrossTransportRetriesAndDistinctAcrossCalls() = runBlocking {
        val observedOpIds = mutableListOf<String>()
        val attempts = AtomicInteger(0)
        val provider = ScriptedToolProvider(
            descriptors = listOf(readOnlyDescriptor("read_item")),
            onCall = { _, _, ctx ->
                observedOpIds += ctx.operationId
                if (attempts.incrementAndGet() == 1) throw IOException("transient reset")
                ToolCallResult(true, """{"ok":true}""")
            },
        )
        val controller = newController(provider, StubHookChain(), RuntimeObligationLedger("s6"))
        val ctx = baseContext()
        val policy = EffectiveToolExecutionPolicy(
            effectKind = RuntimeEffectKind.READ_ONLY,
            trustLevel = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            requiresApproval = false,
            flushBeforeCall = false,
            parallelReadOnlySafe = true,
            retryableOnTransportLoss = true,
        )
        val first = controller.executeBackendToolUse(
            ToolUse(QUALIFIED_READ, "{}", ToolSource.BACKEND, "call-1"), ctx, QUALIFIED_READ, executionPolicy = policy,
        )
        val second = controller.executeBackendToolUse(
            ToolUse(QUALIFIED_READ, "{}", ToolSource.BACKEND, "call-2"), ctx, QUALIFIED_READ, executionPolicy = policy,
        )
        assertTrue(first.contains("\"ok\":true"))
        assertTrue(second.contains("\"ok\":true"))
        assertEquals(3, observedOpIds.size)
        assertTrue(observedOpIds[0].isNotBlank())
        assertEquals(observedOpIds[0], observedOpIds[1])
        assertNotEquals(observedOpIds[0], observedOpIds[2])
    }

    @Test
    fun unknownCommitStatusNeverAutoRetriesEvenWhenRetryableAndAllowed() = runBlocking {
        val cases = listOf(
            ToolCallResult(
                success = false,
                resultJson = """{"ok":false,"code":"UNCERTAIN","retryable":true}""",
                retryable = true,
                commitStatus = RuntimeCommitStatus.UNKNOWN,
            ),
            ToolCallResult(
                success = false,
                resultJson = """{"ok":false,"code":"UNCERTAIN","commitStatus":"UNKNOWN","retryable":true}""",
                retryable = true,
            ),
        )
        for ((index, result) in cases.withIndex()) {
            val provider = ScriptedToolProvider(
                descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA, idempotent = true)),
                onCall = { _, _, _ -> result },
            )
            val ledger = RuntimeObligationLedger("s7-$index")
            val controller = newController(provider, StubHookChain(), ledger)
            val ctx = baseContext()
            val toolSet = singleBackendToolSet(
                provider, ctx, RECORD_SCHEMA, requiresApproval = false, retryableOnTransportLoss = true,
            )
            val event = ModelEvent.ToolCall("c-$index", QUALIFIED_WRITE, """{"value":"v","meta":{"id":1,"tag":"t"}}""")
            val results = mutableListOf<cc.noharry.agent.spi.model.ModelMessage>()
            controller.handleBackendTool(event, results, ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)

            assertEquals("case $index must not auto-retry", 1, provider.calls.get())
            val toolJson = results.last().content
            assertTrue(toolJson, toolJson.contains(""""commitStatus":"UNKNOWN""""))
            assertTrue(toolJson, toolJson.contains(""""retryable":false"""))
            val outcome = ledger.snapshot().single()
            assertEquals(RuntimeActionStatus.UNKNOWN, outcome.status)
            assertEquals(RuntimeCommitStatus.UNKNOWN, outcome.commitStatus)
            assertFalse(outcome.retryable)
        }
    }

    @Test
    fun postDispatchExceptionOnMutatingCallRecordsUnknownNotNotCommitted() = runBlocking {
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ -> throw IOException("socket closed after send") },
        )
        val ledger = RuntimeObligationLedger("s8")
        val controller = newController(provider, StubHookChain(), ledger)
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA, requiresApproval = false)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"v","meta":{"id":1,"tag":"t"}}""")
        val results = mutableListOf<cc.noharry.agent.spi.model.ModelMessage>()

        controller.handleBackendTool(event, results, ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        assertEquals(1, provider.calls.get())
        val toolJson = results.last().content
        assertTrue(toolJson, toolJson.contains(""""commitStatus":"UNKNOWN""""))
        assertTrue(toolJson, toolJson.contains(""""retryable":false"""))
        val outcome = ledger.snapshot().single()
        assertEquals(RuntimeActionStatus.UNKNOWN, outcome.status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, outcome.commitStatus)
        assertFalse(outcome.retryable)
    }

    @Test
    fun ledgerAndControllerDistinguishCancelBeforeVsAfterDispatch() = runBlocking {
        val ledger = RuntimeObligationLedger("s9")
        val descA = RuntimeActionDescriptor("srv", "op_a", RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL)
        val descB = RuntimeActionDescriptor("srv", "op_b", RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL)
        val descC = RuntimeActionDescriptor("srv", "op_c", RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL)
        val a = ledger.declareRequiredMutating("r1", descA, """{"k":1}""")!!
        val b = ledger.declareRequiredMutating("r1", descB, """{"k":2}""")!!
        val c = ledger.declareRequiredMutating("r1", descC, """{"k":3}""")!!
        ledger.markStarted(b.obligationId)
        ledger.recordOutcome(c.copy(status = RuntimeActionStatus.UNKNOWN, commitStatus = RuntimeCommitStatus.UNKNOWN))
        ledger.markCancelled()

        val byId = ledger.snapshot().associateBy { it.obligationId }
        assertEquals(RuntimeActionStatus.CANCELLED, byId.getValue(a.obligationId).status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, byId.getValue(a.obligationId).commitStatus)
        assertEquals(RuntimeActionStatus.CANCELLED, byId.getValue(b.obligationId).status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, byId.getValue(b.obligationId).commitStatus)
        assertEquals(RuntimeActionStatus.CANCELLED, byId.getValue(c.obligationId).status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, byId.getValue(c.obligationId).commitStatus)

        assertLiveCancelBeforeAndAfterDispatch()
    }

    @Test
    fun roundSurfacePreservesUnknownCommitStatusAfterToolStarted() {
        val unknown = toolOutcomeUnknownResult("write_record")
        assertTrue(unknown, unknown.contains(""""commitStatus":"UNKNOWN""""))
        assertTrue(unknown, unknown.contains(""""retryable":false"""))

        val book = RecordBook()
        val span = SpanRef("s1", "t1")
        val call = book.append(ToolCallRecord(request = 1L, index = 0, callId = "c1", name = "write_record", arguments = "{}"), span)
        val beforeStart = (RoundSurface.result(call, book.records, cancelled = true, BlobSource.NONE).content as LoggedText.Inline).text
        assertFalse(beforeStart, beforeStart.contains("UNKNOWN"))

        book.append(ToolStartedRecord("c1", "write_record", source = DynamicToolSource.BACKEND, readOnly = false), span)
        val afterStart = (RoundSurface.result(call, book.records, cancelled = true, BlobSource.NONE).content as LoggedText.Inline).text
        assertTrue(afterStart, afterStart.contains(""""code":"TOOL_CALL_CANCELLED""""))
        assertTrue(afterStart, afterStart.contains(""""commitStatus":"UNKNOWN""""))
    }

    @Test
    fun normalizerMapsUnknownCommitToUnknownActionStatusAndNonRetryable() {
        val outcome = normalizeTransportResult(
            obligationId = "o1",
            actionName = "write_record",
            success = false,
            resultJson = """{"ok":false,"code":"TIMEOUT","commitStatus":"UNKNOWN","retryable":true}""",
            retryable = true,
        )
        assertEquals(RuntimeActionStatus.UNKNOWN, outcome.status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, outcome.commitStatus)
        assertFalse(outcome.retryable)
    }

    private suspend fun assertLiveCancelBeforeAndAfterDispatch() {
        val entered = CompletableDeferred<Unit>()
        val provider = ScriptedToolProvider(
            descriptors = listOf(mutatingDescriptor("write_record", RECORD_SCHEMA)),
            onCall = { _, _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            },
        )
        val postDispatchLedger = RuntimeObligationLedger("live-after")
        val controllerAfter = newController(provider, StubHookChain(), postDispatchLedger)
        val ctx = baseContext()
        val toolSet = singleBackendToolSet(provider, ctx, RECORD_SCHEMA, requiresApproval = false)
        val event = ModelEvent.ToolCall("c-after", QUALIFIED_WRITE, """{"value":"v","meta":{"id":1,"tag":"t"}}""")
        val jobAfter = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            controllerAfter.handleBackendTool(event, mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        }
        entered.await()
        jobAfter.cancel()
        jobAfter.join()
        val afterOutcome = postDispatchLedger.snapshot().single()
        assertEquals(RuntimeActionStatus.CANCELLED, afterOutcome.status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, afterOutcome.commitStatus)

        val preDispatchLedger = RuntimeObligationLedger("live-before")
        val limiter = ToolExecutionLimiter(maxConcurrentCalls = 1)
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val blocker = scope.async { limiter.withPermit { holding.complete(Unit); release.await() } }
        holding.await()
        val controllerBefore = newController(provider, StubHookChain(), preDispatchLedger, limiter = limiter)
        val waitingBefore = CompletableDeferred<Unit>()
        val jobBefore = scope.launch {
            waitingBefore.complete(Unit)
            controllerBefore.handleBackendTool(event, mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        }
        waitingBefore.await()
        kotlinx.coroutines.delay(50)
        jobBefore.cancel()
        jobBefore.join()
        release.complete(Unit)
        blocker.await()
        val beforeOutcome = preDispatchLedger.snapshot().single()
        assertEquals(RuntimeActionStatus.CANCELLED, beforeOutcome.status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, beforeOutcome.commitStatus)
    }

    private fun newController(
        provider: ToolProvider,
        hooks: HookChainPort,
        ledger: RuntimeObligationLedger,
        limiter: ToolExecutionLimiter = ToolExecutionLimiter(),
    ): NativeToolUseController = NativeToolUseController(
        mcpRegistry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf(provider.providerId to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY)),
        workspace = null,
        hookChain = hooks,
        toolExecutionLimiter = limiter,
        obligationLedger = ledger,
    )

    private fun singleBackendToolSet(
        provider: ToolProvider,
        ctx: MaterializerContext,
        schema: String,
        requiresApproval: Boolean = true,
        retryableOnTransportLoss: Boolean = false,
    ): DynamicToolSet {
        val policy = EffectiveToolExecutionPolicy(
            effectKind = RuntimeEffectKind.MUTATING,
            trustLevel = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            requiresApproval = requiresApproval,
            flushBeforeCall = true,
            parallelReadOnlySafe = false,
            retryableOnTransportLoss = retryableOnTransportLoss,
        )
        val entry = DynamicToolEntry(
            modelTool = ModelTool(QUALIFIED_WRITE, schema),
            source = DynamicToolSource.BACKEND,
            backendToolName = QUALIFIED_WRITE,
            action = RuntimeActionDescriptor(provider.providerId, "write_record", RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL),
            executionPolicy = policy,
        )
        return DynamicToolSet(listOf(entry))
    }

    private fun baseContext(): MaterializerContext = MaterializerContext(
        sessionId = "s-1",
        runId = "r-1",
        requestId = "q-1",
        approvalPolicy = ApprovalPolicy.ASK,
    )

    private fun mutatingDescriptor(name: String, schema: String, idempotent: Boolean = false): ToolDescriptor =
        ToolDescriptor(
            name = name,
            description = name,
            inputSchemaJson = schema,
            effectKind = RuntimeEffectKind.MUTATING.name,
            completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
            annotations = ToolAnnotations(readOnlyHint = false, idempotentHint = idempotent),
        )

    private fun readOnlyDescriptor(name: String): ToolDescriptor =
        ToolDescriptor(
            name = name,
            description = name,
            inputSchemaJson = """{"type":"object"}""",
            effectKind = RuntimeEffectKind.READ_ONLY.name,
            annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true),
        )

    private class ScriptedToolProvider(
        private val descriptors: List<ToolDescriptor>,
        private val onCall: suspend (String, String, ToolCallContext) -> ToolCallResult,
    ) : ToolProvider {
        override val providerId: String = "srv"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val calls = AtomicInteger(0)
        override suspend fun listTools(): List<ToolDescriptor> = descriptors
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return onCall(toolName, argumentsJson, context)
        }
    }

    private class StubHookChain(
        private val onPre: suspend (ToolUse, HookContext) -> PreToolUseOutcome = { call, _ -> PreToolUseOutcome.Allowed(call) },
    ) : HookChainPort {
        override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext): PreToolUseOutcome = onPre(call, context)
        override suspend fun postToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) = Unit
        override suspend fun onRunStarted(context: HookContext) = Unit
        override suspend fun onRunFinished(result: cc.noharry.agent.spi.reliability.RuntimeResult, context: HookContext) = Unit
    }

    private companion object {
        const val QUALIFIED_WRITE = "mcp__srv__write_record"
        const val QUALIFIED_READ = "mcp__srv__read_item"
        const val RECORD_SCHEMA =
            """{"type":"object","required":["value"],"properties":{"value":{"type":"string"},"meta":{"type":"object","properties":{"id":{"type":"integer"},"tag":{"type":"string"}}}}}"""
    }
}
