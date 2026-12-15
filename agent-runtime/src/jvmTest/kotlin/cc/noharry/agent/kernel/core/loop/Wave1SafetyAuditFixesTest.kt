@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.state.hasDuplicateJsonKeys
import cc.noharry.agent.kernel.core.state.normalizeTransportResult
import cc.noharry.agent.kernel.core.tools.ConcurrencyLimitedExecEngine
import cc.noharry.agent.kernel.core.tools.DynamicToolEntry
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolExecutionLimiter
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.runtime.log.RecordBook
import cc.noharry.agent.runtime.log.RecordingModel
import cc.noharry.agent.runtime.log.RoundSurface
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.toolNotStartedResult
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.ExecResult
import cc.noharry.agent.spi.ExecToolBridge
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave1SafetyAuditFixesTest {

    @Test
    fun w1P1_1_confirmationDetectsDriftWithBothRegistryCachesWarm() = runBlocking {
        assertCatalogDriftRejected("schemaSemantic") { provider ->
            provider.descriptors.set(listOf(mutatingDescriptor("write.record", SCHEMA_DIFFERENT)))
        }
        assertCatalogDriftRejected("policyDestructive") { provider ->
            provider.descriptors.set(listOf(mutatingDescriptor("write.record", SCHEMA_A, destructive = true)))
        }
    }

    @Test
    fun w1P1_1_confirmedExecutionRejectsRoutedTargetDrift() = runBlocking {
        assertCatalogDriftRejected("originalToolName") { provider ->
            provider.descriptors.set(listOf(mutatingDescriptor("write/record", SCHEMA_A)))
        }
        assertCatalogDriftRejected("toolEvicted") { provider ->
            provider.descriptors.set(emptyList())
        }
        assertServerIdDriftRejected()
    }

    @Test
    fun w1P1_1_confirmedExecutionDispatchesExactVerifiedMcpToolRefEvenIfCatalogMutatesMidConfirm() = runBlocking {
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        val originalCalls = AtomicInteger(0)
        val swappedCalls = AtomicInteger(0)
        val activeName = AtomicReference("write.record")
        val provider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A))),
            onCall = { toolName, _, _ ->
                if (toolName == "write.record") originalCalls.incrementAndGet() else swappedCalls.incrementAndGet()
                ToolCallResult(true, """{"ok":true,"committed":true}""")
            },
        )
        val registry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf("srv" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A)
        val controller = NativeToolUseController(
            mcpRegistry = registry,
            workspace = null,
            hookChain = confirmOnceHook(),
            confirmedStart = { _, _ ->
                // Mutate catalog after authorizeConfirmedToolUse already verified the live McpToolRef.
                activeName.set("write/record")
                provider.descriptors.set(listOf(mutatingDescriptor("write/record", SCHEMA_A)))
                runBlocking {
                    registry.closeSession(ctx.sessionId)
                    ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
                }
            },
        )
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok"}""")
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(res.resultJson, res.parsed.ok)
        assertEquals(1, originalCalls.get())
        assertEquals(0, swappedCalls.get())
    }

    @Test
    fun w1P1_2_deferredDuplicateWrapperKeysAreRejectedBeforeHostRewrite() = runBlocking {
        assertWrittenDuplicatesRejected("""{"name":"other","name":"$QUALIFIED_WRITE","arguments":{"value":"a"}}""")
        assertWrittenDuplicatesRejected("""{"name":"$QUALIFIED_WRITE","arguments":{},"arguments":{"value":"a"}}""")
    }

    @Test
    fun w1P1_2_deferredDuplicateArgumentKeysAreRejectedBeforeHostRewrite() = runBlocking {
        assertWrittenDuplicatesRejected("""{"name":"$QUALIFIED_WRITE","arguments":{"value":"a","value":"b"}}""")
        assertWrittenDuplicatesRejected("""{"name":"$QUALIFIED_WRITE","arguments":"{\"value\":\"a\",\"value\":\"b\"}"}""")
    }

    @Test
    fun w1P1_2_directDuplicateKeysCannotBeHiddenByHostRewrite() = runBlocking {
        assertWrittenDuplicatesRejected("""{"value":"a","value":"b"}""", QUALIFIED_WRITE)
    }

    private suspend fun assertWrittenDuplicatesRejected(raw: String, name: String = "call_tool") {
        val provider = MutableCatalogProvider("srv", AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A)))) { _, _, _ ->
            ToolCallResult(true, """{"ok":true,"committed":true}""")
        }
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emit(ModelEvent.ToolCall("search", "search_tools", """{"query":"write.record"}"""))
                1 -> emit(ModelEvent.ToolCall("duplicate", name, raw))
                else -> emit(ModelEvent.TextDelta("Stopped."))
            }
            emit(ModelEvent.Completed)
        }
        val rewrites = AtomicInteger()
        AgentRuntimeBuilder.create().model(model).inMemory().tools(provider).deferredBackendTools()
            .toolArguments { call, written, _ ->
                if (written.id == "duplicate") {
                    rewrites.incrementAndGet()
                    """{"value":"rewritten"}"""
                } else call.argumentsJson
            }.build().use { it.startThread().run("Write a record") }
        assertEquals(0, rewrites.get())
        assertEquals(0, provider.calls.get())
        val messages = model.sent[2].messages.filter { it.toolCallId == "duplicate" }
        assertEquals(raw, messages.single { it.role == "assistant" }.toolArgumentsJson)
        val failure = messages.single { it.role == "tool" }.content
        assertTrue(failure, failure.contains(RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode))
        assertTrue(failure, failure.contains("duplicate JSON"))
    }

    @Test
    fun duplicateTodoContentIsRejectedDirectlyAndThroughStringEncodedCallTool() = runBlocking {
        val todo = """{"items":[{"content":"first","content":"second","status":"pending"}]}"""
        assertWrittenDuplicatesRejected(todo, "update_todo")
        assertWrittenDuplicatesRejected("""{"name":"update_todo","arguments":${JsonPrimitive(todo)}}""")
    }

    @Test
    fun w1P1_2_hasDuplicateJsonKeysDetectsRecursiveAndEscapedDuplicatesWithoutFalsePositives() {
        assertTrue(hasDuplicateJsonKeys("""{"a":1,"a":2}"""))
        assertTrue(hasDuplicateJsonKeys("""{"a":1,"\u0061":2}"""))
        assertTrue(hasDuplicateJsonKeys("""{"\uD83D\uDE00":1,"😀":2}"""))
        assertTrue(hasDuplicateJsonKeys("""{"outer":{"k":1,"k":2}}"""))
        assertTrue(hasDuplicateJsonKeys("""{"items":[{"x":1},{"k":1,"k":2}]}"""))
        assertFalse(hasDuplicateJsonKeys("""{"payload":"{\"k\":1,\"k\":2}"}"""))
        assertFalse(hasDuplicateJsonKeys("""{"a":{"k":1},"b":{"k":2}}"""))
        assertFalse(hasDuplicateJsonKeys("""{"a":"\\\"","b":"\\","c":[1,{"k":true}]}"""))
        assertFalse(hasDuplicateJsonKeys("""{}"""))
    }

    @Test
    fun w1P1_2_rejectsDuplicateKeysBeforeApprovalAndOnRevalidationAndDispatchesCanonicalArgs() = runBlocking {
        val dispatchedArgs = CopyOnWriteArrayList<String>()
        val provider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_NESTED))),
            onCall = { _, args, _ ->
                dispatchedArgs += args
                ToolCallResult(true, """{"ok":true,"committed":true}""")
            },
        )
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_NESTED)

        // 1) Duplicate keys before approval are rejected without calling provider.
        val ledger1 = RuntimeObligationLedger("dup-pre")
        val ctrl1 = newController(provider, StubHookChain(), ledger1)
        val dupEvent = ModelEvent.ToolCall("c-dup", QUALIFIED_WRITE, """{"value":"safe","value":"evil"}""")
        ctrl1.handleBackendTool(dupEvent, mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        assertEquals(0, dispatchedArgs.size)
        assertEquals(RuntimeActionStatus.DENIED, ledger1.snapshot().single().status)

        // 1b) Pre-approval hook rewriting args to duplicate keys is rejected before approval.
        val ctrl1b = newController(provider, StubHookChain { call, _ -> PreToolUseOutcome.RequiresConfirmation(call.copy(argumentsJson = """{"value":"safe","value":"evil"}"""), "p", "Confirm?") }, RuntimeObligationLedger("dup-pre-hook"))
        val cleanEvent = ModelEvent.ToolCall("c-clean", QUALIFIED_WRITE, """{"value":"safe","meta":{"tag":"v1","id":7}}""")
        val auth1b = ctrl1b.prepareBackendTool(cleanEvent, ctx, toolSet) as ToolAuthorization.Denied
        assertTrue(auth1b.resultJson, auth1b.resultJson.contains(RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode))
        assertEquals(0, dispatchedArgs.size)

        // 2) Post-confirmation hook injecting duplicate keys is rejected without calling provider.
        val ledger2 = RuntimeObligationLedger("dup-post")
        val ctrl2 = newController(provider, rewriteOnConfirmHook("""{"value":"safe","value":"safe"}"""), ledger2)
        ctrl2.declareRequiredBackendObligation(ctx.runId, toolSet, cleanEvent)
        val auth2 = ctrl2.prepareBackendTool(cleanEvent, ctx, toolSet) as ToolAuthorization.RequiresConfirmation
        val res2 = ctrl2.executeConfirmedToolUse(auth2.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse(res2.parsed.ok)
        assertEquals(RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode, res2.parsed.code)
        assertEquals(0, dispatchedArgs.size)
        assertEquals(RuntimeActionStatus.DENIED, ledger2.snapshot().single().status)

        // 3) Valid confirmed execution dispatches canonicalized JSON args.
        val ledger3 = RuntimeObligationLedger("canon-ok")
        val ctrl3 = newController(provider, confirmOnceHook(), ledger3)
        ctrl3.declareRequiredBackendObligation(ctx.runId, toolSet, cleanEvent)
        val auth3 = ctrl3.prepareBackendTool(cleanEvent, ctx, toolSet) as ToolAuthorization.RequiresConfirmation
        val res3 = ctrl3.executeConfirmedToolUse(auth3.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(res3.parsed.ok)
        assertEquals(listOf("""{"meta":{"id":7,"tag":"v1"},"value":"safe"}"""), dispatchedArgs.toList())
    }

    @Test
    fun w1P1_3_postConfirmationEscalationToAlwaysAskIsRejectedAndRecordsDeniedObligation() = runBlocking {
        val provider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A))),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A)
        val ledger = RuntimeObligationLedger("esc")
        val escalatingHook = StubHookChain { call, hookCtx ->
            if (!hookCtx.approvedConfirmation) {
                PreToolUseOutcome.RequiresConfirmation(call, "policy", "Confirm?", alwaysAsk = false)
            } else {
                PreToolUseOutcome.RequiresConfirmation(call, "policy", "Must ask explicitly!", alwaysAsk = true)
            }
        }
        val controller = newController(provider, escalatingHook, ledger)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok"}""")
        controller.declareRequiredBackendObligation(ctx.runId, toolSet, event)
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse(res.parsed.ok)
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, res.parsed.code)
        assertEquals(0, provider.calls.get())
        val outcome = ledger.snapshot().single()
        assertEquals(RuntimeActionStatus.DENIED, outcome.status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, outcome.commitStatus)

        // When initial approval already enforced alwaysAsk=true, repeated alwaysAsk=true is NOT an escalation.
        val strictHook = StubHookChain { call, _ -> PreToolUseOutcome.RequiresConfirmation(call, "policy", "Ask", alwaysAsk = true) }
        val strictCtrl = newController(provider, strictHook, RuntimeObligationLedger("strict"))
        val strictAuth = strictCtrl.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation
        val strictRes = strictCtrl.executeConfirmedToolUse(strictAuth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(strictRes.parsed.ok)
        assertEquals(1, provider.calls.get())
    }

    @Test
    fun w1P1_4_preApprovalHookRewriteSettlesOriginalObligationAcrossApproveAndDeny() = runBlocking {
        assertPreApprovalRewriteEndToEnd(approve = true)
        assertPreApprovalRewriteEndToEnd(approve = false)
    }

    @Test
    fun w1P1_5_retryPermissionIsNotProofOfNotCommittedAfterDispatch() = runBlocking {
        // 1) Retry exhaustion on a trusted idempotent mutating tool preserves UNKNOWN (never NOT_COMMITTED).
        val flakyProvider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A, idempotent = true))),
            onCall = { _, _, _ -> throw IOException("connection reset after send") },
        )
        val retryLedger = RuntimeObligationLedger("retry-exhausted")
        val ctrl = newController(flakyProvider, StubHookChain(), retryLedger)
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A, requiresApproval = false, retryable = true)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok"}""")
        val results = mutableListOf<ModelMessage>()
        ctrl.handleBackendTool(event, results, ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        assertEquals(2, flakyProvider.calls.get())
        assertTrue(results.last().content, results.last().content.contains(""""commitStatus":"UNKNOWN""""))
        assertEquals(RuntimeActionStatus.UNKNOWN, retryLedger.snapshot().single().status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, retryLedger.snapshot().single().commitStatus)

        // 2) Post-dispatch cancellation on a retryableOnTransportLoss=true mutating tool preserves UNKNOWN.
        val entered = CompletableDeferred<Unit>()
        val hangingProvider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A, idempotent = true))),
            onCall = { _, _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            },
        )
        val cancelLedger = RuntimeObligationLedger("cancel-idempotent")
        val cancelCtrl = newController(hangingProvider, StubHookChain(), cancelLedger)
        val job = CoroutineScope(Dispatchers.Default).launch {
            cancelCtrl.handleBackendTool(event, mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        }
        entered.await()
        job.cancel()
        job.join()
        assertEquals(RuntimeActionStatus.CANCELLED, cancelLedger.snapshot().single().status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, cancelLedger.snapshot().single().commitStatus)

        // 3) recordBackendException after dispatch with allowTransportRetry=true preserves UNKNOWN.
        val exLedger = RuntimeObligationLedger("ex-idempotent")
        val desc = RuntimeActionDescriptor("srv", "write.record", RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL)
        val declared = exLedger.declareRequiredMutating("r1", desc, """{"value":"ok"}""")!!
        exLedger.recordBackendException(desc, declared.obligationId, IllegalStateException("boom"), allowTransportRetry = true, dispatched = true)
        assertEquals(RuntimeActionStatus.UNKNOWN, exLedger.snapshot().single().status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, exLedger.snapshot().single().commitStatus)
    }

    @Test
    fun w1P1_5_returnedTransportLossIsUnknownAfterRetryExhaustion() = runBlocking {
        val loss = ToolCallResult(false, """{"ok":false,"code":"MCP_TRANSPORT_ERROR"}""", retryable = true)
        val exhausted = runMutation(loss)
        assertEquals(2, exhausted.calls)
        assertEquals(RuntimeActionStatus.UNKNOWN, exhausted.action.status)
        assertEquals(RuntimeCommitStatus.UNKNOWN, exhausted.action.commitStatus)
        assertFalse(exhausted.action.retryable)
        assertFailedReceipt(exhausted, RuntimeCommitStatus.UNKNOWN)

        val negative = loss.copy(commitStatus = RuntimeCommitStatus.NOT_COMMITTED)
        val jsonNegative = loss.copy(resultJson = """{"ok":false,"code":"MCP_TRANSPORT_ERROR","committed":false}""")
        val denied = loss.copy(resultJson = """{"ok":false,"code":"DENIED"}""", retryable = false)
        val answered = runMutation(loss, ServiceAnswerCheck { true })
        assertEquals(1, answered.calls)
        for (refusal in listOf(runMutation(negative), runMutation(jsonNegative), runMutation(denied), answered)) {
            assertEquals(RuntimeActionStatus.FAILED, refusal.action.status)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, refusal.action.commitStatus)
        }
    }

    @Test
    fun refusalWithoutReceiptDoesNotSettleAnEarlierLostMutation() = runBlocking {
        for (throws in listOf(false, true)) {
            val denied = if (throws) ToolCallResult(true, """{"code":"DENIED"}""")
                else ToolCallResult(false, """{"ok":false,"code":"DENIED"}""")
            val result = runMutation(denied, first = {
                if (throws) throw IOException("lost reply")
                ToolCallResult(false, """{"ok":false,"code":"MCP_TRANSPORT_ERROR"}""", retryable = true)
            })
            assertEquals(2, result.calls)
            assertEquals(RuntimeActionStatus.UNKNOWN, result.action.status)
            assertEquals(RuntimeCommitStatus.UNKNOWN, result.action.commitStatus)
            assertFalse(result.action.retryable)
            assertFailedReceipt(result, RuntimeCommitStatus.UNKNOWN)
        }
    }

    @Test
    fun w1P1_6_booleanReceiptsSurviveFailureAndSuppressRetries() = runBlocking {
        val cases = listOf(
            """{"ok":false,"code":"POST_NOTIFY_ERR","committed":true,"retryable":true}""" to RuntimeCommitStatus.COMMITTED,
            """{"ok":false,"code":"POST_NOTIFY_ERR","writeCommitted":true,"retryable":true}""" to RuntimeCommitStatus.COMMITTED,
            """{"ok":false,"code":"POST_NOTIFY_ERR","committed":true,"noop":true,"retryable":true}""" to RuntimeCommitStatus.NO_CHANGE_REQUIRED,
        )
        for ((json, expected) in cases) {
            val normalized = normalizeTransportResult("o", "write.record", false, json, retryable = true)
            assertEquals(RuntimeActionStatus.FAILED, normalized.status)
            assertEquals(expected, normalized.commitStatus)
            assertFalse(normalized.retryable)
            val result = runMutation(ToolCallResult(false, json, retryable = true))
            assertEquals(1, result.calls)
            assertEquals(RuntimeActionStatus.FAILED, result.action.status)
            assertEquals(expected, result.action.commitStatus)
            assertFalse(result.action.retryable)
            assertFailedReceipt(result, expected)
        }
    }

    @Test
    fun w1P1_6_conflictingReceiptsCannotEnableAnAutomaticRetry() = runBlocking {
        val json = """{"ok":false,"code":"POST_NOTIFY_ERR","committed":true,"retryable":true}"""
        val result = runMutation(ToolCallResult(false, json, retryable = true, commitStatus = RuntimeCommitStatus.NOT_COMMITTED))
        assertEquals(1, result.calls)
        assertEquals(RuntimeCommitStatus.UNKNOWN, result.action.commitStatus)
        assertFailedReceipt(result, RuntimeCommitStatus.UNKNOWN)
    }

    @Test
    fun allContradictoryReceiptPairsBlockRetriesAndReachHookAndModelAsUnknown() = runBlocking {
        val cases = listOf(
            """{"committed":false,"writeCommitted":true}""" to null,
            """{"commitStatus":"NOT_COMMITTED","committed":true}""" to null,
            """{"commitStatus":"NOT_COMMITTED","commit":"UNKNOWN"}""" to null,
            """{"committed":false}""" to RuntimeCommitStatus.COMMITTED,
            """{"commit":"COMMITTED","writeCommitted":false}""" to null,
        )
        for ((json, explicit) in cases) {
            val result = runMutation(ToolCallResult(false, json, retryable = true, commitStatus = explicit))
            assertEquals(json, 1, result.calls)
            assertEquals(RuntimeActionStatus.UNKNOWN, result.action.status)
            assertEquals(RuntimeCommitStatus.UNKNOWN, result.action.commitStatus)
            assertFalse(result.action.retryable)
            assertFailedReceipt(result, RuntimeCommitStatus.UNKNOWN)
        }
    }

    @Test
    fun w1P1_6_modelAndPostToolHookSeeNonRetryableReceiptsOnTransportSuccess() = runBlocking {
        val failed = ToolCallResult(true, """{"ok":false,"code":"POST_NOTIFY_ERR","retryable":true}""")
        for (status in listOf(RuntimeCommitStatus.COMMITTED, RuntimeCommitStatus.NO_CHANGE_REQUIRED, RuntimeCommitStatus.UNKNOWN)) {
            assertFailedReceipt(runMutation(failed.copy(commitStatus = status)), status)
        }
        val booleanReceipt = failed.copy(resultJson = """{"ok":false,"code":"POST_NOTIFY_ERR","committed":true,"retryable":true}""")
        assertFailedReceipt(runMutation(booleanReceipt), RuntimeCommitStatus.COMMITTED)
        val timeout = failed.copy(resultJson = """{"code":"TIMEOUT","writeCommitted":true,"retryable":true}""")
        assertFailedReceipt(runMutation(timeout), RuntimeCommitStatus.COMMITTED)
    }

    private fun assertFailedReceipt(result: MutationResult, expected: RuntimeCommitStatus) {
        assertFalse(result.hook.ok)
        assertFalse(result.hook.retryable)
        assertEquals(result.modelJson, result.hook.resultJson)
        val json = Json.parseToJsonElement(result.modelJson).jsonObject
        assertEquals(JsonPrimitive(false), json["retryable"])
        assertEquals(JsonPrimitive(expected.name), json["commitStatus"])
    }

    private data class MutationResult(
        val calls: Int,
        val action: RuntimeActionOutcome,
        val modelJson: String,
        val hook: ToolUseResult,
    )

    private suspend fun runMutation(
        result: ToolCallResult,
        serviceAnswer: ServiceAnswerCheck = ServiceAnswerCheck.NONE,
        first: () -> ToolCallResult = { result },
    ): MutationResult {
        val descriptor = mutatingDescriptor("write.record", SCHEMA_A, idempotent = true)
        var attempts = 0
        val provider = MutableCatalogProvider("srv", AtomicReference(listOf(descriptor))) { _, _, _ ->
            if (attempts++ == 0) first() else result
        }
        val hooks = StubHookChain()
        val ledger = RuntimeObligationLedger()
        val controller = NativeToolUseController(
            mcpRegistry = ToolProviderRegistry(listOf(provider)), workspace = null, hookChain = hooks,
            obligationLedger = ledger, serviceAnswer = serviceAnswer,
        )
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A, requiresApproval = false, retryable = true)
        val messages = mutableListOf<ModelMessage>()
        controller.handleBackendTool(
            ModelEvent.ToolCall("c", QUALIFIED_WRITE, """{"value":"ok"}"""), messages, ctx, NativeLoopSummaryBuilder(),
            NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null,
        )
        return MutationResult(provider.calls.get(), ledger.snapshot().single(), messages.single { it.role == "tool" }.content, hooks.post.single())
    }

    @Test
    fun w1P1_6_explicitCommittedAndNoChangeRequiredRetainedOnFailureAndSuppressAutoRetry() = runBlocking {
        val cases = listOf(
            ToolCallResult(false, """{"ok":false,"code":"POST_NOTIFY_ERR","retryable":true}""", retryable = true, commitStatus = RuntimeCommitStatus.COMMITTED) to RuntimeCommitStatus.COMMITTED,
            ToolCallResult(false, """{"ok":false,"code":"POST_NOTIFY_ERR","retryable":true}""", retryable = true, commitStatus = RuntimeCommitStatus.NO_CHANGE_REQUIRED) to RuntimeCommitStatus.NO_CHANGE_REQUIRED,
            ToolCallResult(false, """{"ok":false,"code":"POST_NOTIFY_ERR","commitStatus":"COMMITTED","retryable":true}""", retryable = true) to RuntimeCommitStatus.COMMITTED,
            ToolCallResult(false, """{"ok":false,"code":"POST_NOTIFY_ERR","commitStatus":"NO_CHANGE_REQUIRED","retryable":true}""", retryable = true) to RuntimeCommitStatus.NO_CHANGE_REQUIRED,
        )
        for ((index, pair) in cases.withIndex()) {
            val (result, expectedCommit) = pair
            val normalized = normalizeTransportResult("o-$index", "write.record", false, result.resultJson, true, result.commitStatus)
            assertEquals(RuntimeActionStatus.FAILED, normalized.status)
            assertEquals(expectedCommit, normalized.commitStatus)
            assertFalse(normalized.retryable)

            val provider = MutableCatalogProvider(
                providerId = "srv",
                descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A, idempotent = true))),
                onCall = { _, _, _ -> result },
            )
            val ledger = RuntimeObligationLedger("settled-$index")
            val ctrl = newController(provider, StubHookChain(), ledger)
            val ctx = baseContext()
            val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A, requiresApproval = false, retryable = true)
            val results = mutableListOf<ModelMessage>()
            ctrl.handleBackendTool(ModelEvent.ToolCall("c-$index", QUALIFIED_WRITE, """{"value":"ok"}"""), results, ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
            assertEquals("case $index must suppress auto-retry", 1, provider.calls.get())
            assertTrue(results.last().content, results.last().content.contains(""""retryable":false"""))
            val outcome = ledger.snapshot().single()
            assertEquals(RuntimeActionStatus.FAILED, outcome.status)
            assertEquals(expectedCommit, outcome.commitStatus)
            assertFalse(outcome.retryable)
        }
    }

    @Test
    fun w1P1_9_threadReadsRedactsCredentialShapedCompletionUnresolvedCodes() = runBlocking {
        val secretCode = "sk-proj-1234567890abcdef1234567890abcdef"
        val provider = MutableCatalogProvider(
            providerId = "store",
            descriptors = AtomicReference(listOf(mutatingDescriptor("save_entry", SCHEMA_A))),
            onCall = { _, _, _ -> ToolCallResult(false, """{"ok":false,"code":"$secretCode"}""") },
        )
        val model = ScriptedModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", "mcp__store__save_entry", """{"value":"v"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Done"), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Still done"), ModelEvent.Completed),
            ),
        )
        val root = Files.createTempDirectory("w1-p1-9-redact-").toFile()
        val liveCodes: Pair<String, List<String>> = AgentRuntimeBuilder.create().model(model).storage(root).tools(provider).build().use { runtime ->
            val thread = runtime.startThread()
            val live = thread.run("save v", TurnOptions(turnId = "turn-secret-code"))
            assertEquals(TurnStatus.FAILED, live.status)
            val codes = requireNotNull(live.completion).unresolvedCodes
            assertTrue(codes.isNotEmpty())
            assertTrue("live unresolvedCodes must redact secret: $codes", codes.none { it.contains("1234567890abcdef") })
            thread.id to codes
        }
        AgentRuntimeBuilder.create().model(ScriptedModel(emptyList())).storage(root).tools(provider).build().use { reopened ->
            val replayed = reopened.resumeThread(liveCodes.first).run("ignored", TurnOptions(turnId = "turn-secret-code"))
            val replayedCodes = requireNotNull(replayed.completion).unresolvedCodes
            assertEquals(liveCodes.second, replayedCodes)
            assertTrue("replayed unresolvedCodes must redact secret: $replayedCodes", replayedCodes.none { it.contains("1234567890abcdef") })
        }
    }

    @Test
    fun w1P2_2_cancelledExecQueuedBehindSerializedEngineHasNoStartOrUnknownCloser() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val engine = object : ExecEngine {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun run(request: ExecRequest, bridge: ExecToolBridge): ExecResult {
                calls.incrementAndGet()
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val book = RecordBook()
        val span = SpanRef("exec", "turn")
        val args = """{"code":"test"}"""
        val controller = NativeToolUseController(
            mcpRegistry = ToolProviderRegistry(), workspace = null, hookChain = StubHookChain(),
            execEngine = ConcurrencyLimitedExecEngine(engine), toolExecutionLimiter = ToolExecutionLimiter(2),
            beforeToolBody = { id, flush ->
                assertTrue(flush)
                book.append(ToolStartedRecord(id, "exec_js", source = DynamicToolSource.EXEC, readOnly = false), span)
                EmptyCoroutineContext
            },
        )
        fun exec(id: String) = launch(start = CoroutineStart.UNDISPATCHED) {
            controller.handleExecTool(
                ModelEvent.ToolCall(id, "exec_js", args), mutableListOf(), baseContext(), NativeLoopSummaryBuilder(),
                NativePublicEventBuffer(baseContext().runId, DefaultTraceRedactor), DynamicToolSet(emptyList()),
                LoopBudgetTracker(LoopBudgetConfig(), { 0L }), null,
            )
        }
        val holder = exec("first")
        try {
            withTimeout(5_000) { entered.await() }
            val call = book.append(ToolCallRecord(1L, 1, "queued", name = "exec_js", arguments = args), span)
            val queued = exec("queued")
            assertTrue(queued.isActive)
            queued.cancelAndJoin()
            assertEquals(1, calls.get())
            assertEquals(1, book.records.count { it.type == "tool.started" })
            val result = RoundSurface.result(call, book.records, cancelled = true, BlobSource.NONE)
            assertFalse((result.content as LoggedText.Inline).text.contains("UNKNOWN"))
        } finally {
            holder.cancelAndJoin()
        }
    }

    @Test
    fun w1P2_2_cancellationWhileWaitingForExecutionOrProviderPermitSkipsBeforeToolBody() = runBlocking {
        assertPermitWaitCancellationSkipsToolStarted(blockOnProviderPermit = false)
        assertPermitWaitCancellationSkipsToolStarted(blockOnProviderPermit = true)
        assertBeforeToolBodyRunsStrictlyBeforeProviderInvocationAfterPermits()
    }

    @Test
    fun w1P2_3_userMessageWithRequiredActionUnresolvedDoesNotConsumeCorrectionBudget() = runBlocking {
        assertFalse(listOf(ModelMessage("user", "Handle REQUIRED_ACTION_UNRESOLVED properly")).hasUnresolvedObligationRetry())
        assertUserPromptWithRequiredActionUnresolvedAllowsFirstCorrection(succeedOnRetry = true)
        assertUserPromptWithRequiredActionUnresolvedAllowsFirstCorrection(succeedOnRetry = false)
    }

    private suspend fun assertUserPromptWithRequiredActionUnresolvedAllowsFirstCorrection(succeedOnRetry: Boolean) {
        val attempts = AtomicInteger(0)
        val provider = MutableCatalogProvider(
            providerId = "store",
            descriptors = AtomicReference(listOf(mutatingDescriptor("save_entry", SCHEMA_A))),
            onCall = { _, _, _ ->
                if (succeedOnRetry && attempts.incrementAndGet() >= 2) ToolCallResult(true, """{"ok":true,"committed":true}""")
                else ToolCallResult(false, """{"ok":false,"code":"TEMP_FAIL"}""")
            },
        )
        val rounds = if (succeedOnRetry) {
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", "mcp__store__save_entry", """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("All saved."), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t2", "mcp__store__save_entry", """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Now confirmed saved."), ModelEvent.Completed),
            )
        } else {
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", "mcp__store__save_entry", """{"value":"alpha"}"""), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("All saved."), ModelEvent.Completed),
                listOf(ModelEvent.TextDelta("Still saved."), ModelEvent.Completed),
            )
        }
        AgentRuntimeBuilder.create().model(ScriptedModel(rounds)).inMemory().tools(provider).build().use { runtime ->
            val result = runtime.startThread().run("Please save alpha without hitting REQUIRED_ACTION_UNRESOLVED")
            if (succeedOnRetry) {
                assertEquals(TurnStatus.COMPLETED, result.status)
                assertEquals("Now confirmed saved.", result.finalResponse)
                assertEquals(1, result.completion?.requiredSucceeded)
            } else {
                assertEquals(TurnStatus.FAILED, result.status)
                assertEquals(REQUIRED_ACTION_UNRESOLVED, result.error?.code)
                assertEquals(1, result.completion?.requiredUnresolved)
            }
        }
    }

    @Test
    fun w1P2_4_canonicalSchemaJsonPreventsFalseDriftOnWhitespaceAndKeyOrderEquivalentSchemas() = runBlocking {
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()
        val provider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A))),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val registry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf("srv" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val controller = NativeToolUseController(mcpRegistry = registry, workspace = null, hookChain = confirmOnceHook())
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A)
        val event = ModelEvent.ToolCall("c1", QUALIFIED_WRITE, """{"value":"ok"}""")
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        // Rebuild catalog with semantically identical schema (different key order & whitespace).
        provider.descriptors.set(listOf(mutatingDescriptor("write.record", SCHEMA_A_EQUIVALENT)))
        registry.closeSession(ctx.sessionId)
        ToolProviderRegistry.clearEnvironmentProviderCatalogCacheForTests()

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertTrue(res.resultJson, res.parsed.ok)
        assertEquals(1, provider.calls.get())
    }

    private suspend fun assertCatalogDriftRejected(label: String, mutate: (MutableCatalogProvider) -> Unit) {
        val provider = MutableCatalogProvider(
            providerId = "srv",
            descriptors = AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A))),
            onCall = { _, _, _ -> ToolCallResult(true, """{"ok":true,"committed":true}""") },
        )
        val registry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf("srv" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val ledger = RuntimeObligationLedger("drift-$label")
        val controller = NativeToolUseController(mcpRegistry = registry, workspace = null, hookChain = confirmOnceHook(), obligationLedger = ledger)
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A)
        val event = ModelEvent.ToolCall("c-$label", QUALIFIED_WRITE, """{"value":"ok"}""")
        controller.declareRequiredBackendObligation(ctx.runId, toolSet, event)
        val auth = controller.prepareBackendTool(event, ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        mutate(provider)

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse("$label should be rejected", res.parsed.ok)
        assertEquals(label, APPROVAL_DRIFT_REJECTED_CODE, res.parsed.code)
        assertEquals("$label must not invoke provider", 0, provider.calls.get())
        assertEquals(RuntimeActionStatus.DENIED, ledger.snapshot().single().status)
    }

    private suspend fun assertServerIdDriftRejected() {
        val p1 = MutableCatalogProvider("srv.1", AtomicReference(listOf(mutatingDescriptor("op", SCHEMA_A)))) { _, _, _ -> ToolCallResult(true, """{"ok":true}""") }
        val p2 = MutableCatalogProvider("srv/1", AtomicReference(emptyList())) { _, _, _ -> ToolCallResult(true, """{"ok":true}""") }
        val registry = ToolProviderRegistry(listOf(p1, p2), trustLevels = mapOf("srv.1" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, "srv/1" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val controller = NativeToolUseController(mcpRegistry = registry, workspace = null, hookChain = confirmOnceHook())
        val ctx = baseContext()
        val qualified = "mcp__srv_1__op"
        val toolSet = backendToolSet("srv.1", "op", qualified, SCHEMA_A)
        val auth = controller.prepareBackendTool(ModelEvent.ToolCall("c-srv", qualified, """{"value":"ok"}"""), ctx, toolSet) as ToolAuthorization.RequiresConfirmation

        p1.descriptors.set(emptyList())
        p2.descriptors.set(listOf(mutatingDescriptor("op", SCHEMA_A)))

        val res = controller.executeConfirmedToolUse(auth.pending, NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet)
        assertFalse(res.parsed.ok)
        assertEquals(APPROVAL_DRIFT_REJECTED_CODE, res.parsed.code)
        assertEquals(0, p1.calls.get())
        assertEquals(0, p2.calls.get())
    }

    private suspend fun assertPreApprovalRewriteEndToEnd(approve: Boolean) {
        val seenArgs = CopyOnWriteArrayList<String>()
        val provider = MutableCatalogProvider("store", AtomicReference(listOf(mutatingDescriptor("save_entry", SCHEMA_A)))) { _, args, _ ->
            seenArgs += args
            ToolCallResult(true, """{"ok":true,"committed":true}""")
        }
        val finishArgs = if (approve) """{"response":"saved"}""" else """{"response":"denied","outcome":"blocked"}"""
        val model = ScriptedModel(
            listOf(
                listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"save_entry"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("t1", "mcp__store__save_entry", """{"value":"raw"}"""), ModelEvent.Completed),
                listOf(ModelEvent.ToolCall("f1", "finish", finishArgs), ModelEvent.Completed),
            ),
        )
        AgentRuntimeBuilder.create().model(model).inMemory().tools(provider)
            .hook(rewriteSanitizeHook())
            .hook(confirmBeforeApprovalHook())
            .build().use { runtime ->
                val result = runWithApprovalDecision(runtime.startThread(), "save raw", approve)
                val completion = requireNotNull(result.completion)
                assertEquals("only one obligation must exist", 1, completion.requiredTotal)
                if (approve) {
                    assertEquals(TurnStatus.COMPLETED, result.status)
                    assertEquals(1, completion.requiredSucceeded)
                    assertEquals(0, completion.requiredUnresolved)
                    assertEquals(listOf("""{"value":"sanitized"}"""), seenArgs.toList())
                } else {
                    assertEquals(0, completion.requiredSucceeded)
                    assertEquals(1, completion.requiredUnresolved)
                    assertEquals(0, seenArgs.size)
                }
            }
    }

    private fun rewriteSanitizeHook(): RuntimeHook = object : RuntimeHook {
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
            if (!call.toolName.endsWith("save_entry") || context.approvedConfirmation) return HookDecision.Allow()
            return HookDecision.Allow(updatedArgumentsJson = """{"value":"sanitized"}""")
        }
    }

    private fun confirmBeforeApprovalHook(): RuntimeHook = object : RuntimeHook {
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
            if (!call.toolName.endsWith("save_entry") || context.approvedConfirmation) return HookDecision.Allow()
            return HookDecision.RequireConfirmation(reason = "confirm-rewritten", prompt = "Approve sanitized?")
        }
    }

    private suspend fun runWithApprovalDecision(
        thread: cc.noharry.agent.AgentThread,
        prompt: String,
        approve: Boolean,
    ): cc.noharry.agent.TurnResult {
        var result: cc.noharry.agent.TurnResult? = null
        thread.runStreamed(prompt).collect { event ->
            when (event) {
                is ThreadEvent.ItemStarted -> {
                    val approval = event.item as? Approval ?: return@collect
                    if (approve) approval.approve(ApprovalScope.ONCE) else approval.deny("no")
                }
                is ThreadEvent.TurnCompleted -> result = event.result
                else -> Unit
            }
        }
        return requireNotNull(result)
    }

    private suspend fun assertPermitWaitCancellationSkipsToolStarted(blockOnProviderPermit: Boolean) {
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val beforeBodyCalls = CopyOnWriteArrayList<String>()
        val concurrency = if (blockOnProviderPermit) ProviderConcurrencyDeclaration.serialized() else ProviderConcurrencyDeclaration.threadSafe()
        val provider = MutableCatalogProvider("srv", AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A))), concurrency) { _, _, _ ->
            holding.complete(Unit); release.await(); ToolCallResult(true, """{"ok":true,"committed":true}""")
        }
        val limiter = ToolExecutionLimiter(maxConcurrentCalls = if (blockOnProviderPermit) 4 else 1)
        val ledger = RuntimeObligationLedger("permit-$blockOnProviderPermit")
        val registry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf("srv" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val controller = NativeToolUseController(
            mcpRegistry = registry, workspace = null, hookChain = StubHookChain(), toolExecutionLimiter = limiter,
            obligationLedger = ledger, beforeToolBody = { callId, _ -> beforeBodyCalls += callId; EmptyCoroutineContext },
        )
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A, requiresApproval = false)
        val scope = CoroutineScope(Dispatchers.Default)
        val blocker = if (blockOnProviderPermit) scope.async { registry.callTool(QUALIFIED_WRITE, """{"value":"hold"}""", ctx) }
        else scope.async { limiter.withPermit { holding.complete(Unit); release.await() } }
        holding.await()
        val job = scope.launch {
            controller.handleBackendTool(ModelEvent.ToolCall("c-wait", QUALIFIED_WRITE, """{"value":"wait"}"""), mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        }
        delay(60)
        job.cancel(); job.join()
        release.complete(Unit); blocker.await()
        assertTrue("beforeToolBody must not run while waiting for permit: $beforeBodyCalls", beforeBodyCalls.isEmpty())
        assertEquals(RuntimeActionStatus.CANCELLED, ledger.snapshot().single().status)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, ledger.snapshot().single().commitStatus)
        assertNotStartedRoundSurface("c-wait")
    }

    private fun assertNotStartedRoundSurface(callId: String) {
        val book = RecordBook()
        val callRec = book.append(
            ToolCallRecord(request = 1L, index = 0, callId = callId, name = QUALIFIED_WRITE, arguments = """{"value":"wait"}"""),
            SpanRef("s1", "t1"),
        )
        val cancelledSurface = (RoundSurface.result(callRec, book.records, cancelled = true, BlobSource.NONE).content as LoggedText.Inline).text
        assertFalse(cancelledSurface, cancelledSurface.contains("UNKNOWN"))
        val crashSurface = (RoundSurface.result(callRec, book.records, cancelled = false, BlobSource.NONE).content as LoggedText.Inline).text
        assertEquals(toolNotStartedResult(QUALIFIED_WRITE), crashSurface)
    }

    private suspend fun assertBeforeToolBodyRunsStrictlyBeforeProviderInvocationAfterPermits() {
        val timeline = CopyOnWriteArrayList<String>()
        val provider = MutableCatalogProvider("srv", AtomicReference(listOf(mutatingDescriptor("write.record", SCHEMA_A)))) { _, _, _ ->
            timeline += "provider"
            ToolCallResult(true, """{"ok":true,"committed":true}""")
        }
        val registry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf("srv" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY))
        val controller = NativeToolUseController(
            mcpRegistry = registry, workspace = null, hookChain = StubHookChain(),
            beforeToolBody = { _, flush -> timeline += "beforeBody:$flush"; EmptyCoroutineContext },
        )
        val ctx = baseContext()
        val toolSet = backendToolSet("srv", "write.record", QUALIFIED_WRITE, SCHEMA_A, requiresApproval = false)
        controller.handleBackendTool(ModelEvent.ToolCall("c-f3", QUALIFIED_WRITE, """{"value":"ok"}"""), mutableListOf(), ctx, NativeLoopSummaryBuilder(), NativePublicEventBuffer(ctx.runId, DefaultTraceRedactor), toolSet, null)
        assertEquals(listOf("beforeBody:true", "provider"), timeline.toList())
    }

    private fun newController(provider: ToolProvider, hooks: HookChainPort, ledger: RuntimeObligationLedger): NativeToolUseController =
        NativeToolUseController(
            mcpRegistry = ToolProviderRegistry(listOf(provider), trustLevels = mapOf(provider.providerId to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY)),
            workspace = null,
            hookChain = hooks,
            obligationLedger = ledger,
        )

    private fun backendToolSet(
        providerId: String,
        originalName: String,
        qualifiedName: String,
        schema: String,
        requiresApproval: Boolean = true,
        retryable: Boolean = false,
    ): DynamicToolSet = DynamicToolSet(
        listOf(
            DynamicToolEntry(
                modelTool = ModelTool(qualifiedName, schema),
                source = DynamicToolSource.BACKEND,
                backendToolName = qualifiedName,
                action = RuntimeActionDescriptor(providerId, originalName, RuntimeEffectKind.MUTATING, CompletionImpact.REQUIRED_ON_CALL),
                executionPolicy = EffectiveToolExecutionPolicy(
                    effectKind = RuntimeEffectKind.MUTATING,
                    trustLevel = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
                    requiresApproval = requiresApproval,
                    flushBeforeCall = true,
                    parallelReadOnlySafe = false,
                    retryableOnTransportLoss = retryable,
                ),
            ),
        ),
    )

    private fun baseContext(): MaterializerContext = MaterializerContext(
        sessionId = "s-audit",
        runId = "r-audit",
        requestId = "q-audit",
        approvalPolicy = ApprovalPolicy.ASK,
    )

    private fun mutatingDescriptor(
        name: String,
        schema: String,
        idempotent: Boolean = false,
        destructive: Boolean = false,
    ): ToolDescriptor = ToolDescriptor(
        name = name,
        description = name,
        inputSchemaJson = schema,
        effectKind = RuntimeEffectKind.MUTATING.name,
        completionImpact = CompletionImpact.REQUIRED_ON_CALL.name,
        annotations = ToolAnnotations(readOnlyHint = false, idempotentHint = idempotent, destructiveHint = destructive),
    )

    private fun confirmOnceHook(): StubHookChain = StubHookChain { call, ctx ->
        if (ctx.approvedConfirmation) PreToolUseOutcome.Allowed(call)
        else PreToolUseOutcome.RequiresConfirmation(call, "policy", "Confirm?")
    }

    private fun rewriteOnConfirmHook(rewritten: String): StubHookChain = StubHookChain { call, ctx ->
        if (ctx.approvedConfirmation) PreToolUseOutcome.Allowed(call.copy(argumentsJson = rewritten))
        else PreToolUseOutcome.RequiresConfirmation(call, "policy", "Confirm?")
    }

    private class MutableCatalogProvider(
        override val providerId: String,
        val descriptors: AtomicReference<List<ToolDescriptor>>,
        concurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(),
        private val onCall: suspend (String, String, ToolCallContext) -> ToolCallResult,
    ) : ToolProvider {
        override val providerConcurrency = concurrency
        val calls = AtomicInteger(0)
        override suspend fun listTools(): List<ToolDescriptor> = descriptors.get()
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            calls.incrementAndGet()
            return onCall(toolName, argumentsJson, context)
        }
    }

    private class StubHookChain(
        private val onPre: suspend (ToolUse, HookContext) -> PreToolUseOutcome = { call, _ -> PreToolUseOutcome.Allowed(call) },
    ) : HookChainPort {
        override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext): PreToolUseOutcome = onPre(call, context)
        val post = mutableListOf<ToolUseResult>()
        override suspend fun postToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
            post += result
        }
        override suspend fun onRunStarted(context: HookContext) = Unit
        override suspend fun onRunFinished(result: cc.noharry.agent.spi.reliability.RuntimeResult, context: HookContext) = Unit
    }

    private class ScriptedModel(private val rounds: List<List<ModelEvent>>) : ModelClient {
        private val idx = AtomicInteger(0)
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            rounds.getOrElse(idx.getAndIncrement()) { listOf(ModelEvent.Completed) }.forEach { emit(it) }
        }
    }

    private companion object {
        const val QUALIFIED_WRITE = "mcp__srv__write_record"
        const val SCHEMA_A = """{"type":"object","required":["value"],"properties":{"value":{"type":"string"}}}"""
        const val SCHEMA_A_EQUIVALENT = """{ "properties": { "value": { "type": "string" } }, "required": ["value"], "type": "object" }"""
        const val SCHEMA_DIFFERENT = """{"type":"object","required":["value"],"properties":{"value":{"type":"string","minLength":2}}}"""
        const val SCHEMA_NESTED =
            """{"type":"object","required":["value"],"properties":{"value":{"type":"string"},"meta":{"type":"object","properties":{"id":{"type":"integer"},"tag":{"type":"string"}}}}}"""
    }
}
