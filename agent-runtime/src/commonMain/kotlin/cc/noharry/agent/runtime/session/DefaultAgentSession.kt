@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionSnapshot
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.flow.Flow

/** Functional hook bridging [DefaultAgentSession.startTurn] to Part 2's `TurnEngine`. */
@ExperimentalAgentRuntimeApi
internal fun interface SessionTurnStarter {
    suspend fun startTurn(
        sessionId: SessionId,
        treeId: TreeId,
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
    ): TurnHandle
}

/**
 * Default Ring-1 implementation of [AgentSession] with strictly decoupled execution and observation.
 *
 * - [startTurn] delegates to the injected [SessionTurnStarter] (`TurnEngine`).
 * - [snapshot] performs a lock-free projection via [SessionDirectory.snapshot].
 * - [events] provides lock-free replay + live streaming via [TreeCoordinator.eventsFlow] where
 *   cancelling a collector never cancels an active turn.
 */
internal class DefaultAgentSession(
    override val id: SessionId,
    val treeId: TreeId,
    private val directory: SessionDirectory,
    private val coordinator: TreeCoordinator,
    private val turnStarter: SessionTurnStarter,
) : AgentSession {
    override suspend fun startTurn(
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
    ): TurnHandle {
        // Fail closed if the session/tree has been tombstoned since the handle was acquired.
        directory.resolveSummaryRecord(id)
        return turnStarter.startTurn(id, treeId, input, options, binding)
    }

    override suspend fun snapshot(): SessionSnapshot = directory.snapshot(id)

    override fun events(after: SessionCursor?): Flow<SessionEvent> =
        coordinator.eventsFlow(id, treeId, after)
}
