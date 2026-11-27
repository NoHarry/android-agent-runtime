@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.run
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.AgentRequest
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeTurnObserver
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeCompletionSummary
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.kernel.core.context.BootstrapPrompt
import cc.noharry.agent.kernel.core.context.BootstrapPromptResolver
import cc.noharry.agent.kernel.core.context.ConversationCompactor
import cc.noharry.agent.kernel.core.context.HistoryCompactor
import cc.noharry.agent.kernel.core.loop.LoopBudgetConfig
import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.ToolArguments
import cc.noharry.agent.kernel.core.loop.ModelRetryConfig
import cc.noharry.agent.kernel.core.loop.NativeLoopOutcome
import cc.noharry.agent.kernel.core.loop.NativeLoopSummary
import cc.noharry.agent.kernel.core.loop.NativeToolLoop
import cc.noharry.agent.kernel.core.loop.PendingNativeToolUse
import cc.noharry.agent.kernel.core.loop.RuntimeObligationLedger
import cc.noharry.agent.kernel.core.loop.RuntimeSteeringQueue
import cc.noharry.agent.kernel.core.loop.failed
import cc.noharry.agent.kernel.core.loop.unconfirmedMessages
import cc.noharry.agent.kernel.core.tools.BackendToolExposure
import cc.noharry.agent.kernel.core.tools.NativeSubagentType
import cc.noharry.agent.kernel.core.tools.RuntimeMcpDebugTraceSink
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolExecutionLimiter
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.NetworkToolBackend
import cc.noharry.agent.runtime.Subagents
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.ObligationRecord
import cc.noharry.agent.spi.RuntimeActionOutcome
import cc.noharry.agent.spi.reliability.RuntimeBlocker
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import cc.noharry.agent.runtime.log.DetachedSpans
import cc.noharry.agent.runtime.log.LoggingSessionRecorder
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.probe.ProbeRunAttachment
import cc.noharry.agent.runtime.workspace.BackendToolSearch
import cc.noharry.agent.runtime.workspace.ContextMaterializerRouter
import cc.noharry.agent.runtime.workspace.MaterializerSchemaCacheStore
import cc.noharry.agent.runtime.workspace.ToolSearchPort
import cc.noharry.agent.runtime.workspace.VirtualFileMaterializer
import cc.noharry.agent.runtime.workspace.VirtualWorkspace
import cc.noharry.agent.vfs.VfsFileSystem
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

internal class NativeLoopFactory(
    private val modelClient: ModelClient?,
    private val mcpRegistry: ToolProviderRegistry,
    private val materializerSchemaCache: MaterializerSchemaCacheStore?,
    private val traceRedactor: TraceRedactor,
    private val hookChain: RuntimeHookChain,
    private val bootstrapPrompt: BootstrapPrompt,
    private val promptResolver: BootstrapPromptResolver,
    private val contextRouter: ContextMaterializerRouter?,
    private val loopBudget: LoopBudgetConfig,
    private val toolExecutionLimiter: ToolExecutionLimiter = ToolExecutionLimiter(),
    private val activationStore: ToolActivationStore,
    private val nowEpochMillis: () -> Long,
    private val mcpDebugTraceSink: RuntimeMcpDebugTraceSink = RuntimeMcpDebugTraceSink.None,
    private val todoStore: cc.noharry.agent.kernel.core.context.TodoStorePort? = null,
    private val memoryStore: RuntimeMemoryStore? = null,
    private val historyCompactor: HistoryCompactor? = null,
    private val sessionRecorder: cc.noharry.agent.kernel.core.trace.LoopSessionRecorder = ModelCallIds(),
    private val modelRetryConfig: ModelRetryConfig = ModelRetryConfig(),
    private val execEngine: ExecEngine? = null,
    private val networkToolBackend: NetworkToolBackend = NetworkToolBackend(),
    private val nativeWebFetchEnabled: Boolean = true,
    private val disabledNativeTools: Set<String> = emptySet(),
    private val steeringQueue: RuntimeSteeringQueue = RuntimeSteeringQueue(nowEpochMillis),
    private val probeAttachmentProvider: (AgentRequest, String) -> ProbeRunAttachment =
        { _, runId -> ProbeRunAttachment.disabled(runId) },
    private val contextProviders: List<RuntimeContextProvider> = emptyList(),
    private val turnObservers: List<RuntimeTurnObserver> = emptyList(),
    private val runContext: String = "",
    /** Past it, at a run's start, the runs before it are trimmed (`HistoryTrim`). */
    private val historyLimit: Int = cc.noharry.agent.kernel.core.loop.DEFAULT_HISTORY_LIMIT_BYTES,
    private val backendToolExposure: BackendToolExposure = BackendToolExposure.DIRECT,
    private val runContextAsSystem: Boolean = false,
    private val conversationCompactor: ConversationCompactor? = null,
    private val subagents: Subagents? = null,
    private val nativeWebSearchEnabled: Boolean = false,
    private val loopSettings: LoopSettings = LoopSettings(),
    private val toolArguments: ToolArguments = ToolArguments.AS_WRITTEN,
    /** The span of its thread's log each run writes, by run id (`docs/design/log-as-source-detail.md` 2.3). */
    private val runSpans: cc.noharry.agent.runtime.reliability.RunSpans = cc.noharry.agent.runtime.reliability.RunSpans(),
) {
    /** Runs outside any thread whose status ended them before their result was saved: their span ends with it. */
    private val endingDetached = ConcurrentHashMap<String, RuntimeRunStatus>()

    init {
        runSpans.onResult = ::resultSaved
    }

    /** The spans of the runs outside any thread, in a store of this runtime's own. */
    private val detached = DetachedSpans(nowEpochMillis)
    /** Unique per runtime instance. */
    val runtimeInstanceId: String = UUID.randomUUID().toString()

    /** Survives confirmation / user-input pause until terminal finishAndPersist. */
    private val probeAttachments = ConcurrentHashMap<String, ProbeRunAttachment>()
    private val workspaces = ConcurrentHashMap<String, VfsFileSystem>()
    private val discoveries = ConcurrentHashMap<String, cc.noharry.agent.kernel.core.tools.OnDemandToolDiscovery>()

    suspend fun run(
        request: AgentRequest,
        runId: String,
        workspaceFileSystem: VfsFileSystem?,
        emitPublicEvent: suspend (AgentEvent) -> Unit,
    ): NativeLoopOutcome {
        val probe = try {
            probeAttachmentProvider(request, runId)
        } catch (_: Exception) {
            ProbeRunAttachment.disabled(runId)
        }
        probeAttachments[runId] = probe
        if (workspaceFileSystem != null) {
            workspaces[runId] = workspaceFileSystem
        }
        val cleaned = AtomicBoolean(false)
        suspend fun cleanupOnce(status: String) {
            if (!cleaned.compareAndSet(false, true)) return
            finishProbeRun(runId, status)
        }
        // Terminal probe finalize for successful control flow is owned by DefaultAgentRuntime
        // after observer notify. Unexpected throw/cancel must still release resources once.
        return try {
            if (runSpans.span(runId) == null) openDetached(request, runId)
            loop(runId, workspaceFileSystem, probeAttachment = probe, childRun = subagents?.isSubagentSession(request.sessionId) == true)
                .run(request, runId, emitPublicEvent)
        } catch (cancelled: CancellationException) {
            cleanupOnce("CANCELLED")
            throw cancelled
        } catch (failure: LogFailedException) {
            cleanupOnce("FAILED")
            storageFailed(runId, failure)
        } catch (error: Exception) {
            cleanupOnce("FAILED")
            NativeLoopOutcome.Terminal(
                RuntimeResult(
                    runId = runId,
                    status = RuntimeRunStatus.FAILED,
                    // The cause in one short line: without it a failure seen on someone else's device cannot be told
                    // from any other.
                    response = "Native loop failed: ${loopFailureCause(error)}",
                    errorCode = RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode,
                    recoverable = false,
                    completion = RuntimeCompletionSummary(outcome = RuntimeCompletionOutcome.FAILED),
                ),
                NativeLoopSummary(),
            )
        }
    }

    /**
     * A paused call the user never approved stays in the session's history with why it did not run; in the run's span its
     * placeholder gives way to that refusal (`history.edit REPLACE`, 2.3 "A paused round").
     */
    fun recordUnconfirmed(pending: PendingNativeToolUse, code: String) {
        val unconfirmed = pending.unconfirmedMessages(code)
        runSpans.span(pending.context.runId)?.let { log -> log.quietly { log.replacePlaceholder(pending.toolCallId, unconfirmed.last()) } }
    }

    /** What run [runId]'s steering queue records, as its span logs it (`input.*`, `question.*`); null without a span. */
    fun interactionLog(runId: String): ((cc.noharry.agent.kernel.core.loop.InteractionFact, String?) -> Unit)? =
        runSpans.span(runId)?.let { log -> log::interaction }

    /**
     * Run [result.runId] was ended with [result] (the run state saved it, which its span's `run.finished` carries): a run
     * outside any thread whose status already ended it closes its span now, with its result.
     */
    private fun resultSaved(result: RuntimeResult) {
        val status = endingDetached.remove(result.runId) ?: return
        val log = runSpans.span(result.runId) ?: return
        if (detached.ends(result.runId, status, log)) runSpans.detach(result.runId, log)
    }

    /** What run [runId]'s span records of its obligation ledger's changes made outside its loop (`obligation`). */
    fun obligationLog(runId: String): (RuntimeActionOutcome) -> Unit {
        val log = runSpans.span(runId) ?: return {}
        return { outcome ->
            log.quietly {
                log.append(
                    ObligationRecord(
                        outcome.obligationId, outcome.actionName, outcome.status, outcome.commitStatus, outcome.safeCode, outcome.retryable,
                    ),
                )
            }
        }
    }

    /**
     * Run [runId]'s obligation ledger as its span records it, its unresolved entries then cancelled, each change
     * recorded (`obligation`).
     */
    fun cancelledLedger(runId: String): RuntimeObligationLedger {
        val log = runSpans.span(runId)
        val ledger = RuntimeObligationLedger(log?.ledgerSalt ?: UUID.randomUUID().toString(), obligationLog(runId))
        log?.let { ledger.restore(it.obligations()) }
        ledger.markCancelled()
        return ledger
    }

    /**
     * Run [runId] was cleaned up after its end: a run outside any thread whose result was never saved closes its span
     * without one.
     */
    fun closeDetached(runId: String) {
        val status = endingDetached.remove(runId) ?: return
        val log = runSpans.span(runId) ?: return
        if (detached.ends(runId, status, log)) runSpans.detach(runId, log)
    }

    /** Whether run [runId]'s loop took a round, or held one when it was cut: what it did then has a ledger to settle. */
    fun tookARound(runId: String): Boolean = runSpans.span(runId)?.tookARound() == true

    /** Run [runId] could not be admitted ([blocker]): `loop.notice BLOCKED`, then the event the runtime emits. */
    fun blocked(runId: String, blocker: RuntimeBlocker): AgentEvent.RuntimeBlocked {
        runSpans.span(runId)?.let { log ->
            val details = buildJsonObject {
                put("code", blocker.code)
                put("message", blocker.message)
            }
            log.loopNotice(LoopNoticeKind.BLOCKED, details)
        }
        return AgentEvent.RuntimeBlocked(blocker)
    }

    /** Run [runId] moved to [workspaceId] (`loop.notice WORKSPACE_CHANGED`). */
    fun workspaceChanged(runId: String, workspaceId: String) {
        val log = runSpans.span(runId) ?: return
        log.loopNotice(LoopNoticeKind.WORKSPACE_CHANGED, buildJsonObject { put("workspaceId", workspaceId) })
    }

    suspend fun resumeConfirmedToolUse(
        pending: PendingNativeToolUse,
        emitPublicEvent: suspend (AgentEvent) -> Unit = {},
    ): NativeLoopOutcome {
        val runId = pending.context.runId
        val probe = probeAttachments[runId] ?: ProbeRunAttachment.disabled(runId)
        return logFailureEnds(runId) {
            loop(
                runId,
                workspaceFileSystem = workspaces[runId],
                probeAttachment = probe,
                childRun = subagents?.isSubagentSession(pending.context.sessionId) == true,
            ).resumeConfirmedToolUse(pending, emitPublicEvent)
        }
    }

    suspend fun resumeDeniedToolUse(
        pending: PendingNativeToolUse,
        emitPublicEvent: suspend (AgentEvent) -> Unit,
        code: String = "CONFIRMATION_DENIED",
    ): NativeLoopOutcome {
        val runId = pending.context.runId
        return logFailureEnds(runId) {
            loop(runId, workspaceFileSystem = workspaces[runId],
                probeAttachment = probeAttachments[runId] ?: ProbeRunAttachment.disabled(runId),
                childRun = subagents?.isSubagentSession(pending.context.sessionId) == true)
                .resumeAfterApproval(pending, code, emitPublicEvent)
        }
    }

    /**
     * Runs [block] with [log] as the span run [runId] writes; nothing is logged for a run without one. The run's tool
     * activations are logged as they change (`tools.activation`).
     */
    suspend fun <T> writing(runId: String, log: TurnLog?, block: suspend () -> T): T {
        log?.let {
            runSpans.attach(runId, it)
            activationStore.listen(runId) { activated, unavailable -> it.activations(activated, unavailable) }
        }
        return try {
            block()
        } finally {
            log?.let {
                activationStore.listen(runId, null)
                runSpans.detach(runId, it)
            }
        }
    }

    /**
     * Run [runId] took [status] (its span records it as the run state saves it, `run.status`). A run outside any thread
     * that waits for an answer nothing can give it there closes its span; one that ended closes it once its result is
     * saved, which follows its status.
     */
    fun statusChanged(runId: String, status: RuntimeRunStatus, @Suppress("UNUSED_PARAMETER") previous: RuntimeRunStatus?) {
        val log = runSpans.span(runId) ?: return
        if (status == RuntimeRunStatus.COMPLETED || status == RuntimeRunStatus.FAILED || status == RuntimeRunStatus.CANCELLED) {
            if (detached.owns(runId, log)) endingDetached[runId] = status
            return
        }
        if (detached.ends(runId, status, log)) runSpans.detach(runId, log)
    }

    /** The span run [runId] writes; a run outside any thread opens one in its session's log in this runtime's store. */
    fun span(request: AgentRequest, runId: String): TurnLog = runSpans.span(runId) ?: run {
        openDetached(request, runId)
        checkNotNull(runSpans.span(runId))
    }

    /** Run [runId], outside any thread, writes a span of its session's log in this runtime's own store. */
    private fun openDetached(request: AgentRequest, runId: String) {
        val log = detached.open(request, runId)
        runSpans.attach(runId, log)
        activationStore.listen(runId) { activated, unavailable -> log.activations(activated, unavailable) }
    }

    /** [resume], or the run failed with `STORAGE_FAILED` when its log did (docs/design/log-as-source-detail.md 1.7). */
    private suspend fun logFailureEnds(runId: String, resume: suspend () -> NativeLoopOutcome): NativeLoopOutcome = try {
        resume()
    } catch (failure: LogFailedException) {
        storageFailed(runId, failure)
    }

    /**
     * Persist exactly-once CANCELLED probe evidence for paused/in-flight leftovers.
     * Already-finalized runs are absent from the map and are never rewritten
     * ([ProbeRunAttachment.finishAndPersist] is additionally CAS-idempotent).
     * Call before [closeAll] drains Hub/maps so close evidence exists before resources go away.
     */
    fun persistRemainingProbes(status: String = RuntimeRunStatus.CANCELLED.name) {
        val remaining = ArrayList(probeAttachments.keys)
        for (runId in remaining) {
            runBlocking { finishProbeRun(runId, status) }
        }
    }

    /**
     * Close/abort cleanup: persist remaining paused/in-flight probes as CANCELLED (never
     * rewrite an already-finalized status to ABORTED), clear maps.
     *
     * Only paused/in-flight runs (still in the map) are finished with ABORTED; runs already
     * terminalized by [finishProbeRun] are absent from the map, so their status is never
     * rewritten (ProbeRunAttachment.finishAndPersist is additionally CAS-idempotent).
     */
    fun closeAll() {
        persistRemainingProbes(RuntimeRunStatus.CANCELLED.name)
        detached.close()
        probeAttachments.clear()
        workspaces.clear()
        discoveries.clear()
    }

    /**
     * Exact runtime-scoped terminal finalizer. Idempotent: second call for the same runId is a
     * no-op (CAS on ProbeRunAttachment). Order for hosts: notify turn observers first, then this
     * (finishAndPersist + map cleanup). [incompleteReason] records an explicit
     * incomplete cause in run-meta/probe evidence when observers could not all complete.
     */
    internal suspend fun finishProbeRun(
        runId: String,
        status: String,
        incompleteReason: String? = null,
    ) {
        val probe = probeAttachments.remove(runId)
        workspaces.remove(runId)
        discoveries.remove(runId)
        if (probe != null) {
            try {
                // Idempotent on ProbeRunAttachment (exactly-once terminal drain).
                probe.finishAndPersist(status, incompleteReason)
            } catch (_: Exception) {
            }
        }
    }

    internal fun hasProbeAttachment(runId: String): Boolean = probeAttachments.containsKey(runId)


    private fun loop(
        runId: String,
        workspaceFileSystem: VfsFileSystem? = null,
        probeAttachment: ProbeRunAttachment = ProbeRunAttachment.disabled(runId),
        childRun: Boolean = false,
    ): NativeToolLoop {
        val turnLog = checkNotNull(runSpans.span(runId)) { "Run $runId writes no span." }
        return NativeToolLoop(
            modelClient = modelClient,
            mcpRegistry = mcpRegistry,
            workspace = workspaceFileSystem?.let {
                VirtualWorkspace(
                    it,
                    materializer(),
                    mcpRegistry = mcpRegistry,
                    activationStore = activationStore,
                    runId = runId,
                    sessionRecorder = sessionRecorder,
                    onDemandDiscovery = discoveries.getOrPut(runId) { cc.noharry.agent.kernel.core.tools.OnDemandToolDiscovery() },
                    deferBackendTools = backendToolExposure == BackendToolExposure.CALL_TOOL,
                    subagentTools = subagents?.let { it::execute },
                )
            } ?: ToolSearchPort(
                // Without a workspace the model still finds the providers' tools with search_tools.
                BackendToolSearch(
                    mcpRegistry, activationStore, sessionRecorder,
                    discoveries.getOrPut(runId) { cc.noharry.agent.kernel.core.tools.OnDemandToolDiscovery() },
                    deferBackendTools = backendToolExposure == BackendToolExposure.CALL_TOOL,
                    schemaFiles = false,
                ),
            ),
            traceRedactor = traceRedactor,
            hookChain = hookChain,
            bootstrapPrompt = bootstrapPrompt,
            promptResolver = promptResolver,
            loopBudget = loopBudget,
            toolExecutionLimiter = toolExecutionLimiter,
            nowEpochMillis = nowEpochMillis,
            activationStore = activationStore,
            mcpDebugTraceSink = mcpDebugTraceSink,
            todoStore = todoStore,
            memoryStore = memoryStore,
            historyCompactor = historyCompactor,
            sessionRecorder = LoggingSessionRecorder(sessionRecorder, turnLog),
            modelRetryConfig = modelRetryConfig,
            execEngine = execEngine,
            networkToolBackend = networkToolBackend,
            nativeWebFetchEnabled = nativeWebFetchEnabled,
            disabledNativeTools = disabledNativeTools,
            steeringQueue = steeringQueue,
            probeSink = ProbeSessionLoopProbeSink(probeAttachment.session),
            contextProviders = contextProviders,
            turnObservers = turnObservers,
            runtimeInstanceId = runtimeInstanceId,
            runContext = runContext,
            historyLimit = historyLimit,
            backendToolExposure = backendToolExposure,
            runContextAsSystem = runContextAsSystem,
            conversationCompactor = conversationCompactor,
            subagentTools = subagents != null && workspaceFileSystem != null,
            subagentTypes = subagents?.config?.types.orEmpty().map { NativeSubagentType(it.name, it.description) },
            textNeedsFinish = childRun,
            userReachable = !childRun,
            nativeWebSearchEnabled = nativeWebSearchEnabled,
            loopSettings = loopSettings,
            toolArguments = toolArguments,
            turnLog = turnLog,
        )
    }

    private fun materializer(): VirtualFileMaterializer =
        VirtualFileMaterializer(
            mcpRegistry = mcpRegistry,
            activationStore = activationStore,
            nowEpochMillis = nowEpochMillis,
            schemaCacheStore = materializerSchemaCache,
            contextRouter = contextRouter,
        )
}

/**
 * The run's log failed (`docs/design/log-as-source-detail.md` 1.7, 1.10): the run stops without further appends and fails
 * with the log's code, `STORAGE_FAILED` for a write that did not commit, which a later turn may get past.
 */
private fun storageFailed(runId: String, failure: LogFailedException): NativeLoopOutcome.Terminal = NativeLoopOutcome.Terminal(
    RuntimeResult(
        runId = runId,
        status = RuntimeRunStatus.FAILED,
        response = failure.message ?: "The conversation's log could not be written.",
        errorCode = failure.code,
        recoverable = true,
        completion = RuntimeCompletionSummary(outcome = RuntimeCompletionOutcome.FAILED),
    ),
    NativeLoopSummary(),
)

/** An unexpected loop failure as "Type: message", on one line and at most [MAX_LOOP_FAILURE_CHARS], for the result. */
private const val MAX_CAUSE_DEPTH = 16

internal fun loopFailureCause(error: Throwable): String {
    // Bounded: initCause lets a chain loop back on itself (A caused by B caused by A).
    val root = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(MAX_CAUSE_DEPTH).last()
    val message = root.message.orEmpty().replace(WHITESPACE, " ").trim()
    return "${root.javaClass.simpleName}${if (message.isEmpty()) "" else ": $message"}".take(MAX_LOOP_FAILURE_CHARS)
}

private const val MAX_LOOP_FAILURE_CHARS = 160
private val WHITESPACE = Regex("""\s+""")
