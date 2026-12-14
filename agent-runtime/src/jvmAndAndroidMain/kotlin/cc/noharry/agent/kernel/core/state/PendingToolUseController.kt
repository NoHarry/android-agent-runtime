package cc.noharry.agent.kernel.core.state
import cc.noharry.agent.spi.ConfirmationDecision
import cc.noharry.agent.spi.PendingConfirmation
import cc.noharry.agent.kernel.core.loop.NativeLoopOutcome
import cc.noharry.agent.kernel.core.loop.PendingNativeToolUse
import cc.noharry.agent.platform.PlatformReentrantLock

internal class PendingToolUseController {
    private val lock = PlatformReentrantLock()
    private val states = hashMapOf<String, PendingNativeToolUse>()

    fun record(pending: PendingConfirmation, toolUse: PendingNativeToolUse) {
        lock.withLock { states[pending.pendingId] = toolUse }
    }

    /** Forgets the paused call and returns it, so a run that ends here can still be recorded. */
    fun remove(pendingId: String): PendingNativeToolUse? = lock.withLock { states.remove(pendingId) }

    fun clearRun(runId: String) {
        lock.withLock {
            val iterator = states.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.context.runId == runId) {
                    iterator.remove()
                }
            }
        }
    }

    fun cachedStateCount(): Int = lock.withLock { states.size }

    suspend fun resume(
        decision: ConfirmationDecision,
        execute: suspend (PendingNativeToolUse) -> NativeLoopOutcome,
    ): NativeLoopOutcome? {
        val state = lock.withLock { states.remove(decision.pendingId) } ?: return null
        return execute(state.copy(context = state.context.copy(requestId = decision.requestId)))
    }
}
