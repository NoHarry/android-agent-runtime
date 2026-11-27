@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime
import android.util.Log
import cc.noharry.agent.appserver.session.ConversationInputsCache
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** The input a run gets: what a plugin stands in for it, else what the person sent. */
internal suspend fun ConversationInputsCache.prepareRunInput(sessionId: String, text: String): Pair<String, PreviousExchange?> {
    val previous = previousExchange(sessionId)
    // A plugin may stand its own input in (a pick of an offered option carries its checked call); each hears of every turn.
    // Bounded by PREPARE_INPUT_TIMEOUT_MS so a slow or locked plugin callback cannot stall turn admission (D8).
    val prepared = AppHost.additions.inputs.mapNotNull { prepare ->
        try {
            withTimeout(PREPARE_INPUT_TIMEOUT_MS) { prepare(sessionId, text, previous) }
        } catch (timeout: TimeoutCancellationException) {
            Log.w("AppServer", "plugin prepareInput timed out after ${PREPARE_INPUT_TIMEOUT_MS}ms", timeout)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            Log.w("AppServer", "plugin prepareInput failed", failure)
            null
        }
    }
    return (prepared.firstOrNull() ?: text) to previous
}

private const val PREPARE_INPUT_TIMEOUT_MS = 2_000L

@cc.noharry.agent.appserver.AppServerPluginApi
val ANSWERABLE_STATUSES = setOf(RuntimeRunStatus.COMPLETED.name, RuntimeRunStatus.WAITING_USER_INPUT.name)
