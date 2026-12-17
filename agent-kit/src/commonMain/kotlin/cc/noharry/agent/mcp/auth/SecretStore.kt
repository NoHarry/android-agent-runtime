package cc.noharry.agent.mcp.auth

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock

/**
 * Platform-neutral storage SPI for OAuth tokens and dynamically registered client credentials.
 *
 * Host applications should back this with Android Keystore / EncryptedSharedPreferences, iOS Keychain,
 * or an OS credential vault on desktop. [InMemorySecretStore] is provided for tests and ephemeral sessions.
 */
interface SecretStore {
    suspend fun get(key: String): String?

    suspend fun put(key: String, value: String)

    suspend fun delete(key: String)
}

/**
 * Thread-safe in-memory [SecretStore] implementation backed by [KitReentrantLock].
 * Never exposes stored secret values in [toString].
 */
class InMemorySecretStore : SecretStore {
    private val lock = KitReentrantLock()
    private val entries = linkedMapOf<String, String>()

    override suspend fun get(key: String): String? = lock.withLock { entries[key] }

    override suspend fun put(key: String, value: String) {
        lock.withLock { entries[key] = value }
    }

    override suspend fun delete(key: String) {
        lock.withLock { entries.remove(key) }
    }

    /** Snapshot of currently stored keys (values are never returned). */
    fun keys(): Set<String> = lock.withLock { entries.keys.toSet() }

    /** Removes all stored secrets. */
    fun clear() {
        lock.withLock { entries.clear() }
    }

    override fun toString(): String = "InMemorySecretStore(entries=${lock.withLock { entries.size }})"
}
