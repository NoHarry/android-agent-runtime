@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalScope

/** A credential-safe view that keeps the original approval's live decision ownership. */
internal class PublicApproval(private val original: Approval, private val text: (String) -> String) : Approval() {
    override val id get() = original.id
    override val turnId get() = original.turnId
    override val tool get() = original.tool
    override val arguments get() = text(original.arguments)
    override val domain get() = text(original.domain)
    override val reason get() = text(original.reason)
    override val expiresAt get() = original.expiresAt
    override val status get() = original.status
    override val state get() = original.state
    override val alwaysAsk get() = original.alwaysAsk
    override val origin get() = original.origin
    override fun equals(other: Any?): Boolean = other is PublicApproval && original == other.original
    override fun hashCode(): Int = original.hashCode()
    override suspend fun approve(scope: ApprovalScope) = original.approve(scope)
    override suspend fun deny(reason: String?) = original.deny(reason)
}
