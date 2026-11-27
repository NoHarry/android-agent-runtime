@file:OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.InternalAgentRuntimeApi

/**
 * Registers credentials immediately on an already opened store, without opening or reading storage. The app server
 * uses this for a plugin enabled after its long-lived store was built. The caller owns the returned registration
 * and closes it before releasing that store; each model runtime separately retains its builder's credential leases.
 */
@InternalAgentRuntimeApi
fun AgentRuntime.registerLogCredentials(values: () -> Collection<String>): AutoCloseable {
    val facade = this as? DefaultThreadRuntime ?: throw IllegalArgumentException("Not a runtime this library built.")
    facade.checkOpen()
    return facade.logs.logs.secrets.register(values)
}
