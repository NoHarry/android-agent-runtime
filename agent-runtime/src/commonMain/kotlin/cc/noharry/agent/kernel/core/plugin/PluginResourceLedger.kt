package cc.noharry.agent.kernel.core.plugin
import cc.noharry.agent.kernel.core.ReferenceIdentityKey

internal class PluginResourceLedger(
    private val claimFirst: (AutoCloseable) -> Boolean = { true },
    private val releaseClaim: (AutoCloseable) -> Unit = {},
) {
    private val resources = mutableListOf<AutoCloseable>()
    private val ownedIdentities = HashMap<ReferenceIdentityKey, Unit>()

    fun <T : AutoCloseable> own(resource: T): T {
        val key = ReferenceIdentityKey(resource)
        if (ownedIdentities.containsKey(key)) {
            return resource
        }
        if (!claimFirst(resource)) {
            return resource
        }
        ownedIdentities[key] = Unit
        resources += resource
        return resource
    }

    fun snapshot(): List<AutoCloseable> = resources.toList()

    fun rollback() {
        resources.asReversed().forEach { resource ->
            closeSafely(resource)
            releaseClaim(resource)
        }
        resources.clear()
        ownedIdentities.clear()
    }
}
