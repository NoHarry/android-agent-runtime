@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.trajectory.TrajectoryRepository
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Idempotent per-run teardown; a replaced or drained run must never close twice. [close] returns before the runtime's
 * log store has closed; [closeAndJoin] waits for it ([joinRuntime]), for a caller about to delete the run's root.
 */
internal class ActiveRunResources(
    private val closeRuntime: () -> Unit,
    private val closeMemorySession: () -> Unit,
    private val closeSubscription: () -> Unit = {},
    private val joinRuntime: suspend () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching(closeSubscription)
        runCatching(closeRuntime)
        runCatching(closeMemorySession)
    }

    /** [close], then waits until the runtime's log store has closed; a second call only waits. */
    suspend fun closeAndJoin() {
        close()
        try {
            joinRuntime()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A store that fails to close has kept what it flushed; the deletion's own wait still guards the root.
        }
    }
}

/** Named-args wrap: a trailing lambda here is closeSubscription, not closeMemorySession. */
internal fun String.toConfirmationStatus(): ConfirmationStatus = when {
    contains("expired", ignoreCase = true) -> ConfirmationStatus.EXPIRED
    contains("consumed", ignoreCase = true) -> ConfirmationStatus.CONSUMED
    contains("missing", ignoreCase = true) -> ConfirmationStatus.FAILED
    contains("failed", ignoreCase = true) -> ConfirmationStatus.FAILED
    else -> ConfirmationStatus.FAILED
}

internal const val CONFIRMATION_REQUIRED_DECISION = "confirmation_required"

internal fun bindTrajectorySubscription(
    repository: TrajectoryRepository?,
    runtime: AgentRuntime,
    sessionId: String,
    resources: ActiveRunResources,
): ActiveRunResources {
    val subscription = repository?.attachWriter(runtime, sessionId)
    return ActiveRunResources(
        closeRuntime = { resources.close() },
        closeMemorySession = {},
        closeSubscription = { subscription?.close() },
        joinRuntime = { resources.closeAndJoin() },
    )
}

/** Releases per-run [AutoCloseable] resources (such as [cc.noharry.agent.mcp.McpToolProvider] listeners) on teardown. */
internal class ClosingResourcesRuntime(
    private val delegate: AgentRuntime,
    private val owned: List<AutoCloseable>,
) : AgentRuntime by delegate {
    private val released = AtomicBoolean(false)

    private fun releaseOwned() {
        if (!released.compareAndSet(false, true)) return
        owned.forEach { runCatching { it.close() } }
    }

    override fun close() {
        releaseOwned()
        delegate.close()
    }

    override suspend fun closeAndJoin() {
        releaseOwned()
        delegate.closeAndJoin()
    }
}
