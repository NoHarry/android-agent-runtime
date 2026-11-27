package cc.noharry.agent.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.Usage
import cc.noharry.agent.kernel.core.tools.TERMINAL_TOOLS
import cc.noharry.agent.runtime.log.ToolCallElement
import cc.noharry.agent.spi.model.ModelRef
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal val SUBAGENT_TYPE_NAME = Regex("[a-z][a-z0-9-]{0,39}")

/** Who calls a subagent tool. */
internal data class SubagentCall(
    val sessionId: String,
    val runId: String,
    val modelRef: ModelRef?,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
    val callId: String = "",
    val element: ToolCallElement? = null,
)

internal val SUBAGENT_TOOL_NAMES = setOf(SPAWN_AGENT, WAIT_AGENT, CANCEL_AGENT)

/** The subagent tools that act: one starts a child that runs tools of its own, one stops a child. */
internal val ACTING_SUBAGENT_TOOL_NAMES = setOf(SPAWN_AGENT, CANCEL_AGENT)

internal fun SubagentStatus.toJson(now: Long) = buildJsonObject {
    put("id", id)
    put("label", label)
    put("status", state.wireName)
    put("seconds", ((if (finishedAtEpochMillis > 0) finishedAtEpochMillis else now) - startedAtEpochMillis) / MILLIS_PER_SECOND)
    put("toolCalls", toolCalls)
    put("modelCalls", modelCalls)
    if (!state.finished) put("idleSeconds", (now - lastActivityEpochMillis) / MILLIS_PER_SECOND)
    if (latest.isNotEmpty()) put("latest", latest)
    if (result.isNotEmpty()) put("result", result)
    if (error.isNotEmpty()) put("error", error)
}

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

internal fun failure(code: String, message: String): String = buildJsonObject {
    put("ok", false)
    put("code", code)
    put("message", message)
}.toString()

internal fun spawnResult(spec: SubagentSpec): String = buildJsonObject {
    put("ok", true)
    put("id", spec.id)
    put("label", spec.label)
    put("status", "running")
}.toString()

internal fun Collection<SubagentSnapshot>.publicView(book: SubagentLogBook?): List<SubagentSnapshot> =
    if (book == null) toList() else map { it.copy(status = book.publicStatus(it.status)) }

/** Caller holds the Subagents lock. */
internal fun OwedDiscards.payAndTakeCredentials(child: SubagentChild): AutoCloseable? {
    paid(child)
    return child.takeCredentialsIfDone(discardOwed = false)
}

internal inline fun List<SubagentChild>.withCredentialRetries(lock: Any, discards: OwedDiscards, retry: (SubagentChild) -> Unit) {
    try {
        forEach(retry)
    } finally {
        val releases = synchronized(lock) { mapNotNull { it.finishCredentialRetry(it in discards) } }
        releases.forEach(AutoCloseable::close)
    }
}

internal fun defaultChildExceptionHandler(): CoroutineExceptionHandler = CoroutineExceptionHandler { _, failure ->
    if (failure is Error) throw failure
}

internal data class SettleSnapshot(
    val state: SubagentState,
    val result: String,
    val error: String,
    val usage: Usage,
    val modelCalls: Int,
)

internal const val SNAPSHOT_RETRY_WAIT_MILLIS = 250L
internal const val SNAPSHOT_RETRY_COOLDOWN_NANOS = 800_000_000L

internal const val SPAWN_AGENT = "spawn_agent"
internal const val WAIT_AGENT = "wait_agent"
internal const val CANCEL_AGENT = "cancel_agent"
internal const val DEFAULT_WAIT_SECONDS = 30
internal const val MAX_WAIT_SECONDS = 120
internal const val MILLIS_PER_SECOND = 1_000L
internal const val MAX_LABEL_CHARS = 24
internal const val MAX_LATEST_CHARS = 160
internal val TERMINAL_TOOL_NAMES = TERMINAL_TOOLS.map { it.name }.toSet()

/** A child's answer goes into the parent's conversation; past this it is cut. */
internal const val MAX_RESULT_CHARS = 6_000
internal const val STALL_CHECKS = 3
internal const val MIN_TICK_MILLIS = 20L
internal const val PENDING_SETTLE_RETRY_MILLIS = 250L
internal const val STORAGE_FAILED_SETTLE_ERROR = "STORAGE_FAILED: could not persist subagent outcome (retry pending)."
internal const val MAX_TICK_MILLIS = 5_000L

@OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
internal class SubagentChild(
    val spec: SubagentSpec,
    val startedAt: Long,
    private var credentials: AutoCloseable? = null,
    private val storeProvider: () -> SubagentLogBook?,
) {
    private val pin = java.util.concurrent.atomic.AtomicReference<AutoCloseable?>()
    @Volatile var job: kotlinx.coroutines.Job? = null
    private var settlementFinished = false
    private var settlementDurable = false
    private var credentialRetry = false
    private var deleted = false
    private var finalPublicStatus: SubagentStatus? = null
    private var finalModelStatus: SubagentStatus? = null

    /** The job, settlement callbacks and a settlement retry may finish in any order. Caller holds the Subagents lock. */
    fun takeCredentialsIfDone(discardOwed: Boolean, settled: Boolean = false, persisted: Boolean = false): AutoCloseable? {
        if (settled) settlementFinished = true
        if (persisted) settlementDurable = true
        if (credentials == null || credentialRetry || job?.isCompleted != true || settling) return null
        if (deleted) return takeCredentials()
        if (!settlementFinished || !settlementDurable || discardOwed) return null
        // Fallback views still mask the same fields if a later read of the durable result fails.
        val current = rawCachedStatus()
        val book = storeProvider()
        finalPublicStatus = book?.publicStatus(current)?.takeIf { it != current }
        finalModelStatus = book?.maskModelCredentials(current)?.takeIf { it != current }
        return takeCredentials()
    }

    /** The parent was deleted or the Subagents instance has drained all its writes. Caller holds its lock. */
    fun takeCredentials(): AutoCloseable? = credentials.also { credentials = null }

    fun beginCredentialRetry() { credentialRetry = true }

    fun finishCredentialRetry(discardOwed: Boolean): AutoCloseable? {
        credentialRetry = false
        return takeCredentialsIfDone(discardOwed, persisted = !pendingParentSettle)
    }

    fun takeCredentialsAfterFailedSettlement(discardOwed: Boolean): AutoCloseable? {
        settling = false
        return takeCredentialsIfDone(discardOwed, settled = state.finished, persisted = state.finished && !pendingParentSettle)
    }

    fun takeCredentialsAfterDeletion(): AutoCloseable? {
        deleted = true
        return takeCredentialsIfDone(discardOwed = false)
    }

    fun launch(scope: kotlinx.coroutines.CoroutineScope, handler: CoroutineExceptionHandler, onComplete: () -> Unit, run: suspend () -> Unit) {
        val launched = scope.launch(handler, start = kotlinx.coroutines.CoroutineStart.LAZY) { run() }
        job = launched
        launched.invokeOnCompletion { onComplete() }
    }

    fun holdPin(runtime: cc.noharry.agent.runtime.log.RuntimeLogs) {
        runtime.pin(spec.parentSessionId)
        runtime.pin(spec.sessionId)
        val release = AutoCloseable {
            runtime.unpin(spec.sessionId)
            runtime.unpin(spec.parentSessionId)
        }
        if (!pin.compareAndSet(null, release)) release.close()
    }

    fun releasePin() { pin.getAndSet(null)?.close() }
    var state = SubagentState.RUNNING
    var lastActivity = startedAt
    var finishedAt = 0L
    var toolCalls = 0
    var modelCalls = 0
    var inputTokens = 0L
    var cachedTokens = 0L
    var outputTokens = 0L
    var latest = ""
    var result = ""
    var error = ""
    var ownerRunId = spec.parentRunId
    var handedOver = false
    var reportQueued = false
    var settling = false
    var pendingParentSettle = false
    var pendingSettle: SettleSnapshot? = null
    var pendingPersistence: SettlePersistence = SettlePersistence.PERSISTED
    var stallReported = false
    /** When the latest result or stall came in. */
    var newsAt = 0L

    /** News for the host's report: only a result the parent's log holds (T2). */
    fun hasNews(): Boolean = (state.finished && !pendingParentSettle && !handedOver && !reportQueued) ||
        (state == SubagentState.STALLED && !stallReported)

    /** News that ends a wait_agent: a result, whether or not its settlement is written (the wait records it or fails, U2). */
    fun hasWaitNews(): Boolean = (state.finished && !handedOver && !reportQueued) || (state == SubagentState.STALLED && !stallReported)

    /** A callback schedules delivery; it does not consume the durable result. */
    fun notification(): SubagentStatus {
        if (state.finished) reportQueued = true
        if (state == SubagentState.STALLED) stallReported = true
        return modelResultStatus()
    }

    /** The status, marking a result handed over and a stall reported. Caller holds the lock. */
    fun collect(consume: Boolean = true): SubagentStatus {
        if (state.finished && consume) handedOver = true
        if (state == SubagentState.STALLED) stallReported = true
        return modelResultStatus()
    }

    private fun modelResultStatus(): SubagentStatus = status {
        val current = rawCachedStatus()
        val saved = finalModelStatus
        val view = if (saved == null) current else current.copy(
            label = saved.label, latest = saved.latest, result = saved.result, error = saved.error, task = saved.task,
        )
        storeProvider()?.maskModelCredentials(view) ?: view
    }

    fun status(publicView: Boolean = false): SubagentStatus = status { cachedStatus(publicView) }

    private inline fun status(fallback: () -> SubagentStatus): SubagentStatus {
        val store = storeProvider()
        if (pendingParentSettle || settling || store == null ||
            store.hasFailedHandle(spec.parentSessionId) || store.hasFailedHandle(spec.sessionId)
        ) return fallback()
        val logged = try {
            store.snapshot(spec.parentSessionId).firstOrNull { it.status.sessionId == spec.sessionId }?.status
        } catch (_: cc.noharry.agent.runtime.log.LogFailedException) { null }
        return logged?.copy(state = state, lastActivityEpochMillis = lastActivity) ?: fallback()
    }

    /** The snapshot from memory, [delivered] as the parent's log last said (U2). */
    fun cachedSnapshot(delivered: Boolean, publicView: Boolean = false): SubagentSnapshot {
        val status = cachedStatus(publicView)
        val usage = Usage(
            inputTokens = status.inputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            outputTokens = status.outputTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cacheReadTokens = status.cachedTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        return SubagentSnapshot(status, delivered, usage, status.modelCalls, deliveredAtEpochMillis = null)
    }

    fun cachedStatus(publicView: Boolean = false): SubagentStatus {
        val current = rawCachedStatus()
        val masked = finalPublicStatus
        return if (!publicView || masked == null) current else current.copy(
            label = masked.label, latest = masked.latest, result = masked.result, error = masked.error, task = masked.task,
        )
    }

    private fun rawCachedStatus() = SubagentStatus(
        id = spec.id,
        label = spec.label,
        state = state,
        startedAtEpochMillis = startedAt,
        lastActivityEpochMillis = lastActivity,
        finishedAtEpochMillis = finishedAt,
        toolCalls = toolCalls,
        latest = latest,
        result = result,
        error = error,
        parentSessionId = spec.parentSessionId,
        sessionId = spec.sessionId,
        task = spec.task,
        modelCalls = modelCalls,
        inputTokens = inputTokens,
        cachedTokens = cachedTokens,
        outputTokens = outputTokens,
        agentType = spec.agentType.orEmpty(),
    )
}
