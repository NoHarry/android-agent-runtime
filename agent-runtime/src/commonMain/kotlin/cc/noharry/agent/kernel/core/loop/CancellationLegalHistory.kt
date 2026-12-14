package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.tools.withWireCalls
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * A round cut by [original] while it streamed or ran its calls (`docs/design/log-as-source-detail.md` 2.3): [held], the
 * calls it finished with their results, in the form the model wrote them. The loop shows them and closes the round's
 * other calls from its span's records (`RoundSurface`).
 */
internal class LegalHistoryCancellationException(
    val held: List<ModelMessage>,
    val original: CancellationException,
) : CancellationException(original.message) {
    override val cause: Throwable
        get() = original
}

/** The round cut by [error], holding [toolResults], the calls it finished, put back in their written form ([wireCalls]). */
internal fun roundCut(
    error: CancellationException,
    toolResults: List<ModelMessage>,
    wireCalls: Map<String, ModelEvent.ToolCall>,
): LegalHistoryCancellationException = LegalHistoryCancellationException(toolResults.withWireCalls(wireCalls), error)

/** Returns the active coroutine's cancellation exception if already cancelled, or null while active. */
internal suspend fun activeCancellationOrNull(): CancellationException? =
    try {
        currentCoroutineContext().ensureActive()
        null
    } catch (cancelled: CancellationException) {
        cancelled
    }
