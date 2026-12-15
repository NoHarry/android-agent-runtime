package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.server.ServerFaults
import cc.noharry.agent.appserver.server.TurnSubmissionReceipt
import cc.noharry.agent.appserver.session.BACKEND_LIVE
import cc.noharry.agent.appserver.session.LEGACY_BACKEND_LIVE_ALIAS
import cc.noharry.agent.appserver.session.SessionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Tracks in-flight submissions before [RuntimeSessionRunner.startInSession] installs their [ActiveRunRecord]. */
internal class PendingTurnSubmissions {
    private val lock = Any()
    private val pending = LinkedHashMap<TurnSubmissionReceipt, Job>()

    fun register(receipt: TurnSubmissionReceipt, job: Job) {
        val completed = synchronized(lock) {
            if (job.isCompleted) true else {
                pending[receipt] = job
                false
            }
        }
        if (completed) return
        job.invokeOnCompletion { complete(receipt, job) }
    }

    fun complete(receipt: TurnSubmissionReceipt, job: Job) {
        synchronized(lock) { pending.remove(receipt, job) }
    }

    fun count(): Int = synchronized(lock) { pending.size }

    fun cancel(receipt: TurnSubmissionReceipt): Boolean {
        val job = synchronized(lock) { pending.remove(receipt) } ?: return false
        job.cancel()
        return true
    }

    fun cancelForThread(threadId: String): Boolean {
        val jobs = synchronized(lock) {
            val matched = pending.entries.filter { it.key.threadId == threadId }
            matched.forEach { pending.remove(it.key) }
            matched.map { it.value }
        }
        jobs.forEach { it.cancel() }
        return jobs.isNotEmpty()
    }

    fun clear() {
        val jobs = synchronized(lock) {
            val all = pending.values.toList()
            pending.clear()
            all
        }
        jobs.forEach { it.cancel() }
    }
}

/** Synchronous pre-flight check before issuing a [TurnSubmissionReceipt]. */
internal fun canPreflightTurnSubmission(
    appContext: Context,
    scopeActive: Boolean,
    sessions: SessionCoordinator,
    runner: RuntimeSessionRunner,
    backend: String?,
    useSimulatedModel: Boolean,
    loadedConfig: ProviderConfig?,
): Boolean {
    if (!scopeActive) return false
    val sessionId = sessions.activeSessionId
    if (sessionId.isBlank() || sessions.isSessionDeleted(sessionId)) return false
    if (!runner.canAdmitSynchronously(sessionId)) return false
    val requestsLive = backend?.equals(BACKEND_LIVE, ignoreCase = true) == true ||
        backend?.equals(LEGACY_BACKEND_LIVE_ALIAS, ignoreCase = true) == true
    val willUseSimulated = useSimulatedModel && !requestsLive
    if (!willUseSimulated) {
        val activeConfig = loadedConfig ?: runCatching { ProviderConfig.load(appContext) }.getOrNull() ?: return false
        if (!activeConfig.isReady(activeConfig.activeProfile)) return false
    }
    return true
}

internal fun launchTurnSubmission(
    scope: CoroutineScope,
    sessions: SessionCoordinator,
    pending: PendingTurnSubmissions,
    runner: RuntimeSessionRunner,
    appContext: Context,
    text: String,
    modelText: String?,
    receipt: TurnSubmissionReceipt,
    replaceActive: Boolean,
    prepare: suspend () -> Unit,
    applyFlags: () -> Unit,
    onFinally: () -> Unit,
): Job {
    val targetSessionId = receipt.threadId
    sessions.beginSubmitting(targetSessionId)
    lateinit var created: Job
    created = scope.launch(start = CoroutineStart.LAZY) {
        try {
            val handled = try {
                if (replaceActive && runner.isRunningIn(targetSessionId)) runner.stopForReplacement(targetSessionId)
                prepare()
                applyFlags()
                // A run started on the device itself: the plugins hear it (one may take the focus back from another agent's task).
                AppHost.additions.localTurnStarted()
                val intake = RunIntake(receipt.turnId, sessionId = targetSessionId)
                runner.startInSession(appContext, text, intake, modelText, targetSessionId)
            } catch (failure: Throwable) {
                if (ServerFaults.isFatal(failure)) throw failure
                ensureActive() // Explicit cancellation still belongs to the caller.
                ServerFaults.report("Turn submission", failure)
                false
            }
            pending.complete(receipt, created)
            if (!handled) runner.failedSubmission(targetSessionId, receipt.turnId)
        } finally {
            onFinally()
        }
    }
    pending.register(receipt, created)
    created.invokeOnCompletion {
        pending.complete(receipt, created)
        sessions.endSubmitting(targetSessionId)
    }
    created.start()
    return created
}

internal fun stopTurnSubmission(
    receipt: TurnSubmissionReceipt?,
    sessions: SessionCoordinator,
    pending: PendingTurnSubmissions,
    runner: RuntimeSessionRunner,
): Boolean {
    if (receipt == null) {
        val threadId = sessions.activeSessionId
        val cancelledPending = pending.cancelForThread(threadId)
        val running = runner.isRunningIn(threadId)
        if (running) runner.stopSession(threadId)
        return cancelledPending || running
    }
    if (receipt.generation != sessions.ownershipGeneration()) return false
    val cancelledPending = pending.cancel(receipt)
    val runningExact = runner.isRunningExact(receipt.threadId, receipt.turnId)
    if (runningExact) runner.cancelRun(receipt.threadId, receipt.turnId)
    return cancelledPending || runningExact
}
