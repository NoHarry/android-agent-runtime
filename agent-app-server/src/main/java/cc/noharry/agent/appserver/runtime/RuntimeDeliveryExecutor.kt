@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.SteerResult
import cc.noharry.agent.appserver.protocol.OverlayCommand
import cc.noharry.agent.appserver.server.Presenter
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.DeliveryJournal
import cc.noharry.agent.appserver.session.QueuedDelivery
import cc.noharry.agent.appserver.session.SessionCoordinator
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** The queue survives independently of a selected screen; admission always names the claimed thread and stable id. */
internal class RuntimeDeliveryExecutor(
    private val app: Context,
    private val store: () -> AppConversations,
    private val runner: RuntimeSessionRunner,
    private val sessions: SessionCoordinator,
    private val prepare: suspend () -> Unit,
    private val modelReady: () -> Boolean,
    private val recorded: suspend (String, QueuedDelivery, String) -> Unit,
) : DeliveryExecutor {
    override suspend fun plan(row: QueuedDelivery): DeliveryAttempt? {
        prepare()
        val target = deliveryTarget(row, sessions.activeSessionId) { id ->
            !sessions.isSessionDeleted(id) && store().logStatus(id).exists
        } ?: return null
        val running = runner.activeRunSnapshots().any { it.sessionId == target && it.isActive }
        val mode = when {
            running && row.forModel.isBlank() -> return null
            running -> DeliveryMode.STEERED
            row.said != null -> DeliveryMode.RECORDED
            modelReady() -> DeliveryMode.TURN
            else -> return null
        }
        return DeliveryAttempt(target, mode)
    }

    override suspend fun perform(attempt: DeliveryAttempt, row: QueuedDelivery): Boolean {
        if (sessions.isSessionDeleted(attempt.thread)) return false
        if (row.showCard) Presenter.card(OverlayCommand.SHOW)?.let {
            android.util.Log.w("AppServer", "A delivery card could not be shown.")
        }
        val id = DeliveryJournal.turnId(row.key)
        return when (attempt.mode) {
            DeliveryMode.TURN -> start(attempt.thread, row, id)
            DeliveryMode.STEERED -> runner.steerDelivery(attempt.thread, id, row.forModel, row.shown) == SteerResult.ACCEPTED
            DeliveryMode.RECORDED -> runner.recordIdleDelivery(attempt.thread) {
                store().record(attempt.thread, RecordedTurn(row.shown, requireNotNull(row.said), SAID_TURN_SCENE,
                    forModel = recordedExchangeContext(SAID_TURN_SCENE, row.shown, row.said), turnId = id))
                recorded(attempt.thread, row, id)
            }
        }
    }

    private suspend fun start(thread: String, row: QueuedDelivery, id: String): Boolean {
        var busy = false
        SpokenRuns.mark(id)
        val admission = runner.start(app, row.shown, RunIntake(id, thread, replaceActive = false, reliableDelivery = true), row.forModel,
            onBusy = { busy = true })
        try {
            admission.join()
        } finally {
            // start() owns a sibling job. Clear must drain it too, including admission waiting on another run.
            if (!currentCoroutineContext().isActive) withContext(NonCancellable) { admission.cancelAndJoin() }
        }
        return !busy
    }

    override fun awaitingRecord(attempt: DeliveryAttempt, key: String): Boolean =
        attempt.mode != DeliveryMode.RECORDED && runner.activeRunSnapshots().any {
            it.sessionId == attempt.thread && it.isActive &&
                (attempt.mode == DeliveryMode.STEERED || it.requestId == DeliveryJournal.turnId(key))
        }
}

/** Restoring a claim keeps its target across selection changes; a deleted/missing target falls back normally. */
internal suspend fun deliveryTarget(row: QueuedDelivery, selected: String, exists: suspend (String) -> Boolean): String? {
    for (id in listOfNotNull(row.claim?.thread, row.requestedThread, selected).distinct()) {
        if (exists(id)) return id
    }
    return null
}
