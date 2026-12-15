@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.run

import cc.noharry.agent.runtime.thread.ThreadExecutionContext
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.HookFailurePolicy
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.RuntimeHookRegistration
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.kernel.core.loop.HookChainPort
import cc.noharry.agent.kernel.core.loop.PreToolUseOutcome
import cc.noharry.agent.kernel.core.tools.ParsedToolArguments
import cc.noharry.agent.kernel.core.tools.parseToolArguments
import cc.noharry.agent.policy.PolicyAction
import cc.noharry.agent.policy.PolicyContext
import cc.noharry.agent.policy.PolicyDecision
import cc.noharry.agent.policy.PolicyEngine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

internal class RuntimeHookChain(
    hooks: List<RuntimeHookRegistration>,
    parentContext: CoroutineContext = Dispatchers.Default,
    private val drainTimeoutMillis: Long = DEFAULT_HOOK_DRAIN_TIMEOUT_MILLIS,
    private val observationSink: (suspend (HookObservationRecord) -> Unit)? = null,
    defaultRuntimeObservationSink: (suspend (HookObservationRecord) -> Unit)? = null,
    threadGenerationProvider: ((String) -> Long?)? = null,
    cancellationDispatcher: CoroutineDispatcher? = null,
) : HookChainPort {
    private val hooks: List<RuntimeHookRegistration> = normalizeRegistrations(hooks)
    private val hookExceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Hook cancellation/completion handler failures and orphaned child errors must never crash the host.
    }
    // Independent of the caller and the hooks. A settlement timeout must never discard queued cancellations.
    private val cancellations = CoroutineScope(SupervisorJob() + (cancellationDispatcher ?: hookCancellationDispatcher) + hookExceptionHandler)
    private val shutdown = CoroutineScope(SupervisorJob() + (cancellationDispatcher ?: hookShutdownDispatcher) + hookExceptionHandler)
    private val unsettled = ConcurrentHashMap.newKeySet<UnsettledHook>()
    private val scopeJob = SupervisorJob(parentContext[Job])
    private val observationScope = CoroutineScope(parentContext.minusKey(Job) + hookExceptionHandler + scopeJob)
    private val lifecycleLock = Any()
    private var closed = false
    private var closeStarted = false
    private val closeComplete = CompletableDeferred<Unit>()
    private val inFlightPostToolJobs = ConcurrentHashMap.newKeySet<TrackedPostToolJob>()
    private val runtimeObservationSink =
        AtomicReference<(suspend (HookObservationRecord) -> Unit)?>(defaultRuntimeObservationSink)
    private val threadGenerationProvider =
        AtomicReference<((String) -> Long?)?>(threadGenerationProvider)
    private val activeHookJob = ThreadLocal<Job?>()

    init {
        require(drainTimeoutMillis >= 0L) { "drainTimeoutMillis must be non-negative." }
    }

    fun bindRuntimeObservationSink(sink: (suspend (HookObservationRecord) -> Unit)?) {
        runtimeObservationSink.set(sink)
    }

    fun bindThreadGenerationProvider(provider: ((String) -> Long?)?) {
        threadGenerationProvider.set(provider)
    }

    fun isClosed(): Boolean = synchronized(lifecycleLock) { closed }

    fun markClosing() {
        synchronized(lifecycleLock) { closed = true }
    }

    fun cancelSession(sessionId: String) {
        val selfJob = activeHookJob.get()
        inFlightPostToolJobs
            .filter { it.sessionId == sessionId && it.job !== selfJob }
            .forEach { it.job.cancel() }
    }

    suspend fun closeAndJoin(drainTimeoutMillis: Long = this.drainTimeoutMillis) {
        require(drainTimeoutMillis >= 0L) { "drainTimeoutMillis must be non-negative." }
        val selfJob = activeHookJob.get()
        val (leader, jobsToDrain) = claimCloseJobs(selfJob)
        if (!leader) {
            if (selfJob == null) closeComplete.await()
            return
        }
        try {
            if (jobsToDrain.isNotEmpty() && drainTimeoutMillis > 0L) {
                withTimeoutOrNull(drainTimeoutMillis) { jobsToDrain.forEach { it.join() } }
            }
        } finally {
            try {
                withContext(NonCancellable) {
                    try {
                        cancelAndSettle(jobsToDrain + scopeJob)
                    } finally {
                        inFlightPostToolJobs.clear()
                    }
                }
            } finally {
                closeComplete.complete(Unit)
            }
        }
    }

    fun close(drainTimeoutMillis: Long = this.drainTimeoutMillis) {
        runBlocking { closeAndJoin(drainTimeoutMillis) }
    }

    suspend fun awaitClosed() {
        if (activeHookJob.get() != null) return
        val shouldWait = synchronized(lifecycleLock) { closed || closeStarted }
        if (shouldWait) closeComplete.await()
    }

    internal fun activePostToolJobCountForTest(): Int = inFlightPostToolJobs.size

    internal fun isScopeCancelledForTest(): Boolean = scopeJob.isCancelled

    suspend fun preToolUse(call: ToolUse, context: HookContext): HookDecision {
        return when (val outcome = preToolUseOutcome(call, context)) {
            is PreToolUseOutcome.Allowed -> HookDecision.Allow(
                updatedArgumentsJson = outcome.toolUse.argumentsJson.takeIf { it != call.argumentsJson },
            )
            is PreToolUseOutcome.Denied -> HookDecision.Deny(outcome.code, outcome.reason)
            is PreToolUseOutcome.RequiresConfirmation -> HookDecision.RequireConfirmation(
                reason = outcome.reason,
                prompt = outcome.prompt,
                alwaysAsk = outcome.alwaysAsk,
            )
            is PreToolUseOutcome.BlockedAndContinue -> HookDecision.BlockAndContinue(
                reason = outcome.reason,
                prompt = outcome.prompt,
            )
        }
    }

    override suspend fun preToolUseOutcome(call: ToolUse, context: HookContext): PreToolUseOutcome {
        val arguments = when (val parsed = parseToolArguments(call.toolName, call.argumentsJson)) {
            is ParsedToolArguments.Invalid -> return PreToolUseOutcome.Denied(
                code = RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode,
                reason = "Tool ${call.toolName} arguments must be a JSON object.",
            )
            is ParsedToolArguments.Valid -> parsed.arguments
        }
        return preToolUseOutcome(call, context, arguments)
    }

    internal suspend fun preToolUseOutcome(
        call: ToolUse,
        context: HookContext,
        arguments: JsonObject,
    ): PreToolUseOutcome {
        var currentCall = call
        var currentArguments = arguments
        var rewritten = false
        val confirmations = mutableListOf<HookDecision.RequireConfirmation>()
        for (registration in hooks) {
            if (!registration.matcher.matches(currentCall)) continue
            when (val decision = registration.preToolUseSafely(currentCall, context, currentArguments)) {
                is HookDecision.Allow -> {
                    val updated = decision.updatedArgumentsJson ?: continue
                    val parsed = parseToolArguments(currentCall.toolName, updated)
                    if (parsed !is ParsedToolArguments.Valid) return invalidUpdatedArguments(currentCall.toolName)
                    currentCall = currentCall.copy(argumentsJson = updated)
                    currentArguments = parsed.arguments
                    rewritten = true
                }
                is HookDecision.Deny -> return PreToolUseOutcome.Denied(decision.code, decision.reason)
                is HookDecision.RequireConfirmation -> confirmations += decision
                is HookDecision.BlockAndContinue -> return PreToolUseOutcome.BlockedAndContinue(
                    toolUse = currentCall,
                    reason = decision.reason,
                    prompt = decision.prompt,
                )
            }
        }
        if (rewritten) {
            evaluateRewrittenPolicy(currentCall, context, currentArguments, confirmations)?.let { return it }
        }
        return aggregatePreToolOutcome(currentCall, confirmations)
    }

    override suspend fun postToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
        val generationProvider = threadGenerationProvider.get()
        val expectedGeneration = generationProvider?.invoke(context.sessionId)
        val staleAtLaunch = generationProvider != null && expectedGeneration == null
        hooks.forEach { registration ->
            if (registration.hook is PolicyHookAdapter) return@forEach
            if (!registration.matcher.matches(call)) return@forEach
            if (staleAtLaunch) {
                emitSkippedStale(registration, HookObservationPhase.POST_TOOL_USE, context, call)
            } else {
                launchPostToolObservation(registration, call, result, context, expectedGeneration)
            }
        }
    }

    override suspend fun onRunStarted(context: HookContext) {
        hooks.forEach { registration ->
            if (registration.hook is PolicyHookAdapter) return@forEach
            if (isClosed()) {
                emitSkippedStale(registration, HookObservationPhase.TURN_STARTED, context)
            } else {
                observeSafely(registration, HookObservationPhase.TURN_STARTED, context, allowHeadStart = true) {
                    onTurnStarted(context)
                }
            }
        }
    }

    override suspend fun onRunFinished(result: RuntimeResult, context: HookContext) = Unit

    suspend fun onTurnFinished(result: cc.noharry.agent.TurnResult, context: HookContext) {
        hooks.forEach { registration ->
            if (registration.hook is PolicyHookAdapter) return@forEach
            if (isClosed()) {
                emitSkippedStale(registration, HookObservationPhase.TURN_FINISHED, context)
            } else {
                observeSafely(registration, HookObservationPhase.TURN_FINISHED, context, allowHeadStart = true) {
                    onTurnFinished(result, context)
                }
            }
        }
    }

    private suspend fun evaluateRewrittenPolicy(
        call: ToolUse,
        context: HookContext,
        arguments: JsonObject,
        confirmations: MutableList<HookDecision.RequireConfirmation>,
    ): PreToolUseOutcome? {
        val policyHook = hooks.firstOrNull { it.hook is PolicyHookAdapter } ?: return null
        return when (val decision = policyHook.preToolUseSafely(call, context, arguments)) {
            is HookDecision.Allow -> null
            is HookDecision.Deny -> PreToolUseOutcome.Denied(decision.code, decision.reason)
            is HookDecision.RequireConfirmation -> {
                confirmations += decision
                null
            }
            is HookDecision.BlockAndContinue -> PreToolUseOutcome.BlockedAndContinue(
                toolUse = call,
                reason = decision.reason,
                prompt = decision.prompt,
            )
        }
    }

    private fun aggregatePreToolOutcome(
        call: ToolUse,
        confirmations: List<HookDecision.RequireConfirmation>,
    ): PreToolUseOutcome {
        val confirmation = confirmations.aggregatedConfirmation()
        return if (confirmation == null) {
            PreToolUseOutcome.Allowed(call)
        } else {
            PreToolUseOutcome.RequiresConfirmation(
                toolUse = call,
                reason = confirmation.reason,
                prompt = confirmation.prompt,
                alwaysAsk = confirmation.alwaysAsk,
            )
        }
    }

    private suspend fun launchPostToolObservation(
        registration: RuntimeHookRegistration,
        call: ToolUse,
        result: ToolUseResult,
        context: HookContext,
        expectedGeneration: Long?,
    ) {
        val entry = synchronized(lifecycleLock) {
            if (closed) {
                null
            } else {
                val job = observationScope.launch(start = CoroutineStart.LAZY) {
                    runPostToolObservation(
                        registration = registration,
                        call = call,
                        result = result,
                        context = context,
                        expectedGeneration = expectedGeneration,
                        ownerJob = coroutineContext[Job],
                    )
                }
                TrackedPostToolJob(job = job, sessionId = context.sessionId).also { tracked ->
                    inFlightPostToolJobs += tracked
                    job.invokeOnCompletion { inFlightPostToolJobs.remove(tracked) }
                }
            }
        }
        if (entry == null) {
            emitSkippedStale(registration, HookObservationPhase.POST_TOOL_USE, context, call)
            return
        }
        entry.job.start()
    }

    private suspend fun runPostToolObservation(
        registration: RuntimeHookRegistration,
        call: ToolUse,
        result: ToolUseResult,
        context: HookContext,
        expectedGeneration: Long?,
        ownerJob: Job?,
    ) {
        if (isGenerationStale(context.sessionId, expectedGeneration)) {
            emitSkippedStale(registration, HookObservationPhase.POST_TOOL_USE, context, call)
            return
        }
        observeSafely(
            registration = registration,
            phase = HookObservationPhase.POST_TOOL_USE,
            context = context,
            call = call,
            allowHeadStart = false,
            ownerJob = ownerJob,
        ) {
            onPostToolUse(call, result, context)
        }
    }

    private fun isGenerationStale(sessionId: String, expectedGeneration: Long?): Boolean {
        val provider = threadGenerationProvider.get() ?: return false
        val currentGeneration = provider.invoke(sessionId)
        return currentGeneration == null || (expectedGeneration != null && currentGeneration != expectedGeneration)
    }

    private fun claimCloseJobs(selfJob: Job?): Pair<Boolean, List<Job>> =
        synchronized(lifecycleLock) {
            closed = true
            if (closeStarted) {
                false to emptyList()
            } else {
                closeStarted = true
                true to inFlightPostToolJobs.map { it.job }.filter { it !== selfJob }
            }
        }

    private suspend fun cancelAndSettle(jobs: List<Job>) {
        // Shutdown has reserved capacity even when every timeout worker is in a host cancellation handler.
        val pending = jobs.filterNot { it.isCompleted }
        if (pending.isEmpty()) return
        val tasks = pending.map { job -> shutdown.launch { job.cancel() } }
        withTimeoutOrNull(CANCEL_SETTLE_TIMEOUT_MILLIS) {
            tasks.forEach { it.join() }
            pending.forEach { it.join() }
        }
    }

    // A null phase denotes pre-tool authorization. Other callbacks on the same registration remain independent.
    private class UnsettledHook(val registration: RuntimeHookRegistration, val phase: HookObservationPhase?)

    private fun isUnsettled(registration: RuntimeHookRegistration, phase: HookObservationPhase?): Boolean =
        unsettled.any { it.registration === registration && it.phase == phase }

    private suspend fun cancelHook(registration: RuntimeHookRegistration, phase: HookObservationPhase?, job: Job) {
        if (job.isCompleted) return
        val pending = UnsettledHook(registration, phase)
        unsettled.add(pending)
        // Both cancel() itself and the hook's finally can block indefinitely. Quarantine until both settle.
        val task = cancellations.launch {
            try {
                job.cancel()
            } finally {
                job.invokeOnCompletion { unsettled.remove(pending) }
            }
            job.join()
        }
        withTimeoutOrNull(CANCEL_SETTLE_TIMEOUT_MILLIS) { task.join() }
    }

    private suspend fun RuntimeHookRegistration.preToolUseSafely(
        call: ToolUse,
        context: HookContext,
        arguments: JsonObject,
    ): HookDecision = try {
        if (isUnsettled(this, null)) {
            failureDecision("A previous runtime hook invocation has not stopped.")
        } else {
            val execContext = currentCoroutineContext()[ThreadExecutionContext] ?: EmptyCoroutineContext
            val deferred = observationScope.async(hookWorkers + execContext) {
                val currentHook = hook
                if (currentHook is PolicyHookAdapter) currentHook.onPreToolUse(call, context, arguments)
                else currentHook.onPreToolUse(call, context)
            }
            try {
                withTimeout(timeoutMillis) { deferred.await() }
            } finally {
                cancelHook(this, null, deferred)
            }
        }
    } catch (error: TimeoutCancellationException) {
        failureDecision(error.message ?: "Runtime hook timed out.")
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        failureDecision(error.message ?: "Runtime hook failed.")
    }

    private fun RuntimeHookRegistration.failureDecision(reason: String): HookDecision =
        when (failurePolicy) {
            HookFailurePolicy.FAIL_CLOSED -> HookDecision.Deny(
                code = RuntimeErrorCode.HOOK_FAILED.wireCode,
                reason = reason,
            )
            HookFailurePolicy.FAIL_OPEN -> HookDecision.Allow()
        }

    private suspend fun observeSafely(
        registration: RuntimeHookRegistration,
        phase: HookObservationPhase,
        context: HookContext,
        call: ToolUse? = null,
        allowHeadStart: Boolean,
        ownerJob: Job? = null,
        block: suspend RuntimeHook.() -> Unit,
    ) {
        val startedNanos = System.nanoTime()
        val done = if (allowHeadStart) CountDownLatch(1) else null
        val execContext = currentCoroutineContext()[ThreadExecutionContext] ?: EmptyCoroutineContext
        val (status, errorType) = if (isUnsettled(registration, phase)) {
            HookObservationStatus.SKIPPED_UNSETTLED to null
        } else {
            val deferred = launchHookDeferred(ownerJob, done, execContext) { registration.hook.block() }
            try {
                awaitHookDeferred(deferred, done, registration.timeoutMillis, startedNanos)
            } finally {
                cancelHook(registration, phase, deferred)
            }
        }
        emitObservation(
            HookObservationRecord(
                runId = context.runId,
                sessionId = context.sessionId,
                requestId = context.requestId,
                hookId = registration.registrationId,
                phase = phase,
                status = status,
                durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos),
                toolName = call?.toolName,
                toolCallId = call?.toolCallId?.takeIf { it.isNotEmpty() },
                errorType = errorType,
            ),
        )
    }

    private fun launchHookDeferred(
        ownerJob: Job?,
        done: CountDownLatch?,
        execContext: CoroutineContext,
        block: suspend () -> Unit,
    ): Deferred<Unit> =
        observationScope.async(hookWorkers + execContext) {
            val selfJob = ownerJob ?: coroutineContext[Job]
            withContext(activeHookJob.asContextElement(selfJob)) {
                block()
            }
        }.also { deferred ->
            if (done != null) deferred.invokeOnCompletion { done.countDown() }
        }

    private suspend fun awaitHookDeferred(
        deferred: Deferred<Unit>,
        done: CountDownLatch?,
        timeoutMillis: Long,
        startedNanos: Long,
    ): Pair<HookObservationStatus, String?> {
        if (done != null) {
            // Give fast/synchronous hooks (e.g. onTurnFinished deleting a thread before a queued turn resumes on a
            // single-threaded event loop) a brief head start without yielding, while keeping blocking hooks bounded.
            val headStartMs = minOf(timeoutMillis, HEAD_START_CAP_MILLIS)
            if (headStartMs > 0L) done.await(headStartMs, TimeUnit.MILLISECONDS)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
        val remainingMs = (timeoutMillis - elapsedMs).coerceAtLeast(1L)
        return try {
            withTimeout(remainingMs) { deferred.await() }
            HookObservationStatus.COMPLETED to null
        } catch (error: TimeoutCancellationException) {
            HookObservationStatus.TIMED_OUT to hookErrorTypeName(error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            HookObservationStatus.FAILED to hookErrorTypeName(error)
        }
    }

    private suspend fun emitSkippedStale(
        registration: RuntimeHookRegistration,
        phase: HookObservationPhase,
        context: HookContext,
        call: ToolUse? = null,
    ) {
        emitObservation(
            HookObservationRecord(
                runId = context.runId,
                sessionId = context.sessionId,
                requestId = context.requestId,
                hookId = registration.registrationId,
                phase = phase,
                status = HookObservationStatus.SKIPPED_STALE,
                durationMs = 0L,
                toolName = call?.toolName,
                toolCallId = call?.toolCallId?.takeIf { it.isNotEmpty() },
            ),
        )
    }

    private suspend fun emitObservation(record: HookObservationRecord) {
        val runtimeSink = runtimeObservationSink.get()?.takeIf { record.shouldRecordTrace() }
        if (runtimeSink == null && observationSink == null) return
        if (record.phase == HookObservationPhase.POST_TOOL_USE) {
            invokeObservationSink(observationSink, record)
            if (runtimeSink != null && diagnosticSlots.tryAcquire()) {
                try {
                    withContext(diagnosticWorkers) { invokeObservationSink(runtimeSink, record) }
                } finally {
                    diagnosticSlots.release()
                }
            }
            return
        }
        // A slow log or sink must not hold terminal delivery. Bound both waiting and outstanding writes.
        if (!diagnosticSlots.tryAcquire()) return
        val write = diagnosticScope.launch {
            invokeObservationSink(observationSink, record)
            invokeObservationSink(runtimeSink, record)
        }
        write.invokeOnCompletion { diagnosticSlots.release() }
        withTimeoutOrNull(DIAGNOSTIC_WAIT_MILLIS) { write.join() }
    }

    private suspend fun invokeObservationSink(
        sink: (suspend (HookObservationRecord) -> Unit)?,
        record: HookObservationRecord,
    ) {
        if (sink == null) return
        try {
            sink(record)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
        } catch (_: Throwable) {
            // Diagnostic recording must never fail or abort tool/turn execution.
        }
    }

    private data class TrackedPostToolJob(
        val job: Job,
        val sessionId: String,
    )

    companion object {
        fun empty(): RuntimeHookChain = RuntimeHookChain(emptyList())
    }
}

private fun normalizeRegistrations(hooks: List<RuntimeHookRegistration>): List<RuntimeHookRegistration> =
    hooks.mapIndexed { index, registration ->
        val resolvedId = registration.registrationId.trim().ifBlank { "hook-$index" }
        if (resolvedId == registration.registrationId) registration else registration.copy(registrationId = resolvedId)
    }

private fun invalidUpdatedArguments(toolName: String): PreToolUseOutcome.Denied =
    PreToolUseOutcome.Denied(
        code = RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode,
        reason = "Tool $toolName updated arguments must be a JSON object.",
    )

private fun List<HookDecision.RequireConfirmation>.aggregatedConfirmation(): HookDecision.RequireConfirmation? =
    when (size) {
        0 -> null
        1 -> first()
        else -> HookDecision.RequireConfirmation(
            reason = map { it.reason }.nonBlankDistinct().joinToString("; ")
                .ifBlank { "Multiple confirmations required." },
            prompt = map { it.prompt }.nonBlankDistinct().joinToString(CONFIRMATION_PROMPT_SEPARATOR)
                .ifBlank { "Approve this action?" },
            alwaysAsk = any { it.alwaysAsk },
        )
    }

private fun List<String>.nonBlankDistinct(): List<String> =
    map { it.trim() }.filter { it.isNotBlank() }.distinct()

private const val CONFIRMATION_PROMPT_SEPARATOR = "\n\n"
// Separate elastic IO views keep blocking hook bodies off the runtime's IO permits, even at IO parallelism 1.
private val hookWorkers = Dispatchers.IO.limitedParallelism(16)
private val diagnosticWorkers = Dispatchers.IO.limitedParallelism(2)
private val diagnosticScope = CoroutineScope(SupervisorJob() + diagnosticWorkers)
private val diagnosticSlots = Semaphore(32)
private const val DIAGNOSTIC_WAIT_MILLIS = 100L

private fun cancellationPool(size: Int, name: String) = Executors.newFixedThreadPool(size) { task ->
    Thread(task, name).apply { isDaemon = true }
}.asCoroutineDispatcher()

private val hookCancellationDispatcher = cancellationPool(4, "agent-hook-cancellation")
private val hookShutdownDispatcher = cancellationPool(2, "agent-hook-shutdown")

private const val HEAD_START_CAP_MILLIS = 25L
private const val CANCEL_SETTLE_TIMEOUT_MILLIS = 50L

internal class PolicyHookAdapter(
    private val policyEngine: PolicyEngine,
) : RuntimeHook {
    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
        when (val parsed = parseToolArguments(call.toolName, call.argumentsJson)) {
            is ParsedToolArguments.Invalid -> HookDecision.Deny(
                code = RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode,
                reason = "Tool ${call.toolName} arguments must be a JSON object.",
            )
            is ParsedToolArguments.Valid -> onPreToolUse(call, context, parsed.arguments)
        }

    internal fun onPreToolUse(call: ToolUse, context: HookContext, arguments: JsonObject): HookDecision =
        when (
            val decision = policyEngine.evaluate(
                action = PolicyAction.Call(
                    toolName = call.toolName,
                    arguments = arguments,
                    source = call.source.name,
                ),
                context = PolicyContext(
                    sessionId = context.sessionId,
                    runId = context.runId,
                    requestId = context.requestId,
                    approvedConfirmation = context.approvedConfirmation,
                ),
            )
        ) {
            PolicyDecision.Allow -> HookDecision.Allow()
            is PolicyDecision.Deny -> HookDecision.Deny(decision.code, decision.reason)
            is PolicyDecision.RequireConfirmation -> HookDecision.RequireConfirmation(
                reason = decision.reason,
                prompt = decision.prompt,
            )
        }
}

internal const val DEFAULT_HOOK_TIMEOUT_MILLIS = 5_000L
