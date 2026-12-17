@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.minimal

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.store.MemorySessionStore

/** A minimal host: supply a model, create a session, and run a turn. */
object MinimalAgent {
    fun build(model: ModelClient): AgentRuntime = DefaultAgentRuntime(
        store = MemorySessionStore(),
        config = RuntimeConfig(modelClient = model),
    )
}
