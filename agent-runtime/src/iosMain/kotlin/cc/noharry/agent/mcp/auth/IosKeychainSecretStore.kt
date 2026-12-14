package cc.noharry.agent.mcp.auth

import cc.noharry.agent.platform.IosKeychainStore

/**
 * [SecretStore] adapter backed by [IosKeychainStore] for persisting MCP OAuth 2.1 tokens and
 * dynamically registered client credentials in the Apple Keychain.
 */
class IosKeychainSecretStore(
    private val keychain: IosKeychainStore,
) : SecretStore {
    override suspend fun get(key: String): String? = keychain.getString(key)

    override suspend fun put(key: String, value: String) {
        keychain.putString(key, value)
    }

    override suspend fun delete(key: String) {
        keychain.delete(key)
    }

    override fun toString(): String = "IosKeychainSecretStore(service=${keychain.service})"
}
