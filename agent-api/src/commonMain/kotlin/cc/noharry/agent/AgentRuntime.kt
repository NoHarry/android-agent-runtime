@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionPage
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/**
 * Coroutine-native embeddable agent runtime contract (`Session -> Turn -> Item / Event`).
 *
 * Supplied by `agent-api` and implemented by `DefaultAgentRuntime` in `agent-runtime`.
 */
@ExperimentalAgentRuntimeApi
interface AgentRuntime {
    /** Creates a durable session with the supplied options and returns a handle to it. */
    suspend fun createSession(options: SessionOptions = SessionOptions()): AgentSession

    /** Fail-closed open by ID: never creates a missing or deleted session. */
    suspend fun openSession(id: SessionId): AgentSession

    /** Fail-closed open by session alias. */
    suspend fun openByAlias(alias: String): AgentSession =
        throw UnsupportedOperationException("This runtime does not support opening sessions by alias.")

    /** Lock-free paginated session listing preserving `nextCursor` and explicit `partial` coverage. */
    suspend fun listSessions(query: SessionQuery = SessionQuery()): SessionPage

    /** Forks an existing session into a new durable session tree. */
    suspend fun forkSession(
        sourceId: SessionId,
        atTurnId: TurnId? = null,
        options: SessionOptions = SessionOptions(),
    ): AgentSession

    /** Permanently deletes a session tree, cascading live turn and subagent cancellation. */
    suspend fun deleteSession(id: SessionId, callerSessionId: SessionId? = null): Boolean

    /** Registers live secrets redacted from persisted records and host views. */
    suspend fun registerSecrets(
        explicitShortLiterals: Boolean = false,
        supplier: () -> Collection<String>,
    ): AutoCloseable = throw UnsupportedOperationException("This runtime does not support secret registration.")

    /** Redacts registered secrets and credential container patterns for host-visible views (`BC-1`/`BC-3`). */
    fun redactText(text: String): String = text

    /** Interrupts active turns and subagents, quiesces active tree leases, and releases resources. */
    suspend fun shutdown()

    companion object
}
