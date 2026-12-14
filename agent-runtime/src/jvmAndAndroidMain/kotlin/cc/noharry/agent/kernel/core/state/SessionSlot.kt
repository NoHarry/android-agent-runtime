@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.state
import cc.noharry.agent.spi.CapabilityKey
import cc.noharry.agent.kernel.core.identityHashCodeOf
import cc.noharry.agent.kernel.core.plugin.CapabilityBinding

internal class SessionSlot(
    val sessionId: String,
    val key: CapabilityKey<*>,
    val binding: CapabilityBinding,
) {
    override fun equals(other: Any?): Boolean =
        other is SessionSlot &&
            sessionId == other.sessionId &&
            key === other.key &&
            binding === other.binding

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + identityHashCodeOf(key)
        result = 31 * result + identityHashCodeOf(binding)
        return result
    }
}
