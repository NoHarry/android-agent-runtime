@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools

import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider

/** Platform-neutral tool-provider resolution view over a compiled runtime blueprint. */
internal interface ToolProviderBlueprint {
    fun resolveSharedToolProviders(): List<ToolProvider>

    fun resolveSessionToolProviders(sessionId: String): List<ToolProvider>

    fun hasToolProviderFactories(): Boolean

    fun providerTrustLevel(providerId: String): ToolExecutionTrustLevel? = null
}
