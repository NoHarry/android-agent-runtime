@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.Usage
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** A child read from its parent's catalogue and its own log, including results already delivered. */
@ExperimentalAgentRuntimeApi
data class SubagentSnapshot(
    /** Host view: credential fields are hidden; model tool results retain their logged content. */
    val status: SubagentStatus,
    /** The result reached a wait/report, or the host explicitly discarded it. */
    val delivered: Boolean,
    /** The child's own P6 total; output excludes reasoning, and input includes cache reads. */
    val usage: Usage,
    val requests: Int,
    val deliveredAtEpochMillis: Long? = null,
)
