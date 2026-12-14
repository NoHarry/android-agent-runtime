package cc.noharry.agent.platform

import cc.noharry.agent.mcp.auth.IosKeychainSecretStore
import cc.noharry.agent.mcp.auth.SecretStore
import kotlinx.coroutines.runBlocking

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosKeychainStoreTest {
    @Test
    fun validatesBlankServiceAccessGroupAndAccount() {
        assertFailsWith<IllegalArgumentException> { IosKeychainStore(service = "   ") }
        assertFailsWith<IllegalArgumentException> { IosKeychainStore(service = "svc", accessGroup = " ") }
        val store = IosKeychainStore(
            service = "cc.noharry.agent.test.validation",
            primaryBackend = InMemoryKeychainBackend(),
        )
        assertFailsWith<IllegalArgumentException> { store.put("", ByteArray(1)) }
        assertFailsWith<IllegalArgumentException> { store.get(" ") }
        assertFailsWith<IllegalArgumentException> { store.delete("") }
    }

    @Test
    fun exercisesSecurityFrameworkAndFallbackOnSimulator() {
        val service = "cc.noharry.agent.test.sim.${PlatformClock.monotonicNanos()}"
        val strictStore = IosKeychainStore(service = service, allowMissingEntitlementFallback = false)
        try {
            strictStore.putString("token", "real-keychain-secret")
            assertEquals("real-keychain-secret", strictStore.getString("token"))
            assertTrue(strictStore.delete("token"))
            assertNull(strictStore.getString("token"))
        } catch (error: IosKeychainException) {
            assertTrue(
                error.isUnavailableInEnvironment,
                "Unexpected Security error: ${error.status} ${error.message}",
            )
        }

        val fallbackStore = IosKeychainStore(service = service, allowMissingEntitlementFallback = true)
        fallbackStore.putString("oauth", "secret-v1")
        assertEquals("secret-v1", fallbackStore.getString("oauth"))
        fallbackStore.putString("oauth", "secret-v2")
        assertEquals("secret-v2", fallbackStore.getString("oauth"))
        assertTrue(fallbackStore.contains("oauth"))
        assertTrue(fallbackStore.delete("oauth"))
        assertFalse(fallbackStore.delete("oauth"))
        assertNull(fallbackStore.getString("oauth"))
    }

    @Test
    fun updatesDuplicatesIsolatesServicesAndCopiesSecretBytes() {
        val backend = InMemoryKeychainBackend()
        val storeA = IosKeychainStore(service = "svc-a", accessGroup = "grp-1", primaryBackend = backend)
        val storeB = IosKeychainStore(service = "svc-b", accessGroup = "grp-1", primaryBackend = backend)
        val storeA2 = IosKeychainStore(service = "svc-a", accessGroup = "grp-2", primaryBackend = backend)

        val raw = byteArrayOf(10, 20, 30, 40)
        storeA.put("api-key", raw)
        raw[0] = 99
        assertContentEquals(byteArrayOf(10, 20, 30, 40), storeA.get("api-key"))
        assertNull(storeB.get("api-key"))
        assertNull(storeA2.get("api-key"))

        storeA.put("api-key", ByteArray(0))
        assertContentEquals(ByteArray(0), storeA.get("api-key"))

        storeA.putString("second", "v2")
        storeB.putString("keep", "alive")
        assertTrue(storeA.deleteAll())
        assertFalse(storeA.deleteAll())
        assertNull(storeA.get("api-key"))
        assertNull(storeA.get("second"))
        assertEquals("alive", storeB.getString("keep"))
    }

    @Test
    fun switchesToFallbackBackendOnlyWhenMissingEntitlementReturned() {
        val failingBackend = object : IosKeychainBackend {
            var calls = 0
            override fun add(service: String, accessGroup: String?, account: String, secret: ByteArray): Int {
                calls++
                return IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT
            }
            override fun update(service: String, accessGroup: String?, account: String, secret: ByteArray): Int =
                IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT
            override fun copyMatching(service: String, accessGroup: String?, account: String): KeychainLookupResult =
                KeychainLookupResult(IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT)
            override fun delete(service: String, accessGroup: String?, account: String): Int =
                IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT
            override fun deleteAll(service: String, accessGroup: String?): Int =
                IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT
        }
        val store = IosKeychainStore(
            service = "svc-fallback",
            allowMissingEntitlementFallback = true,
            primaryBackend = failingBackend,
        )
        assertFalse(store.isUsingFallback)
        store.putString("k1", "val1")
        assertTrue(store.isUsingFallback)
        assertEquals(1, failingBackend.calls)
        assertEquals("val1", store.getString("k1"))
        store.putString("k1", "val2")
        assertEquals("val2", store.getString("k1"))
        assertTrue(store.delete("k1"))
        assertNull(store.getString("k1"))
    }

    @Test
    fun secretStoreAdapterBridgesIosKeychainStore() = runBlocking {
        val keychain = IosKeychainStore(
            service = "svc-oauth-adapter",
            allowMissingEntitlementFallback = true,
            primaryBackend = InMemoryKeychainBackend(),
        )
        val secrets: SecretStore = IosKeychainSecretStore(keychain)
        assertNull(secrets.get("tok"))
        secrets.put("tok", "secret-token-value")
        assertEquals("secret-token-value", secrets.get("tok"))
        assertFalse(secrets.toString().contains("secret-token-value"))
        secrets.delete("tok")
        assertNull(secrets.get("tok"))
    }
}
