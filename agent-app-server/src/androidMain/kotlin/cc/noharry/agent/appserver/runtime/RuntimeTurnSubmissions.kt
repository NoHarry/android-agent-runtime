package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.appserver.server.TurnSubmissionReceipt
import cc.noharry.agent.appserver.session.SessionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Tracks in-flight submissions before [RuntimeSessionRunner.start] installs their [ActiveRunRecord]. */
internal class PendingTurnSubmissions {
    private val lock = Any()
    private val pending = LinkedHashMap<TurnSubmissionReceipt, Job>()

    fun register(receipt: TurnSubmissionReceipt, job: Job) {
        synchronized(lock) { pending[receipt] = job }
        job.invokeOnCompletion { synchronized(lock) { pending.remove(receipt, job) } }
    }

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

internal fun launchTurnSubmission(
    scope: CoroutineScope,
    sessions: SessionCoordinator,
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
    val job = scope.launch {
        try {
            if (replaceActive && runner.isRunningIn(targetSessionId)) runner.stopSession(targetSessionId).join()
            prepare()
            applyFlags()
            // A run started on the device itself: the plugins hear it (one may take the focus back from another agent's task).
            AppHost.additions.localTurnStarted()
            val startJob = runner.start(appContext, text, RunIntake(receipt.turnId, sessionId = targetSessionId), modelText, targetSessionId = targetSessionId)
            try { startJob.join() } catch (cancelled: CancellationException) { startJob.cancel(); throw cancelled }
        } finally {
            onFinally()
        }
    }
    job.invokeOnCompletion { sessions.endSubmitting(targetSessionId) }
    return job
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
    if (receipt.generation != sessions.generation()) return false
    val cancelledPending = pending.cancel(receipt)
    val runningExact = runner.isRunningExact(receipt.threadId, receipt.turnId)
    if (runningExact) runner.cancelRun(receipt.threadId, receipt.turnId)
    return cancelledPending || runningExact
}
