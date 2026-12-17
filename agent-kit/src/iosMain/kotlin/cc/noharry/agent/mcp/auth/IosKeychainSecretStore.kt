package cc.noharry.agent.mcp.auth

/** Host-provided Apple Keychain persistence SPI injected into [IosKeychainSecretStore]. */
interface IosKeychainBacking {
    val service: String
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun delete(key: String)
}

/**
 * [SecretStore] adapter backed by a host-injected [IosKeychainBacking] for persisting MCP OAuth 2.1
 * tokens and dynamically registered client credentials in the Apple Keychain without coupling
 * `:agent-kit` to `:agent-app-server`.
 */
class IosKeychainSecretStore(
    private val backing: IosKeychainBacking,
) : SecretStore {
    override suspend fun get(key: String): String? = backing.getString(key)

    override suspend fun put(key: String, value: String) {
        backing.putString(key, value)
    }

    override suspend fun delete(key: String) {
        backing.delete(key)
    }

    override fun toString(): String = "IosKeychainSecretStore(service=${backing.service})"
}
