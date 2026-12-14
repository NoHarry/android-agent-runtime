package cc.noharry.agent.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import platform.Security.SecCopyErrorMessageString
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecAllocate
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.errSecMissingEntitlement
import platform.Security.errSecNotAvailable
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessGroup
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy

/** Exception thrown when an Apple Keychain operation fails with a non-zero `OSStatus`. */
class IosKeychainException(
    val status: Int,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    /** True when the failure is Apple's `errSecMissingEntitlement` (`-34018`), common in unsigned Simulator binaries. */
    val isMissingEntitlement: Boolean get() = status == ERR_SEC_MISSING_ENTITLEMENT

    /** True when Keychain is unavailable in the host environment (`-34018` or `errSecNotAvailable` `-25291`). */
    val isUnavailableInEnvironment: Boolean
        get() = status == ERR_SEC_MISSING_ENTITLEMENT || status == ERR_SEC_NOT_AVAILABLE

    companion object {
        const val ERR_SEC_MISSING_ENTITLEMENT: Int = -34018
        const val ERR_SEC_NOT_AVAILABLE: Int = -25291
    }
}

/** Internal backend contract allowing unit tests to exercise Keychain semantics with deterministic doubles. */
internal interface IosKeychainBackend {
    fun add(service: String, accessGroup: String?, account: String, secret: ByteArray): Int

    fun update(service: String, accessGroup: String?, account: String, secret: ByteArray): Int

    fun copyMatching(service: String, accessGroup: String?, account: String): KeychainLookupResult

    fun delete(service: String, accessGroup: String?, account: String): Int

    fun deleteAll(service: String, accessGroup: String?): Int
}

internal data class KeychainLookupResult(
    val status: Int,
    val bytes: ByteArray? = null,
)

/**
 * Apple Security framework Keychain secret store for iOS targets.
 *
 * Persists generic password items scoped by [service] (and optional [accessGroup]) using
 * `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`. When [allowMissingEntitlementFallback] is enabled
 * (for unsigned iOS Simulator tests where Security returns `errSecMissingEntitlement` `-34018`), falls
 * back to a process-local thread-safe in-memory backend after attempting the real Security framework call.
 */
class IosKeychainStore internal constructor(
    val service: String,
    val accessGroup: String? = null,
    private val allowMissingEntitlementFallback: Boolean = false,
    private val primaryBackend: IosKeychainBackend = SecurityFrameworkKeychainBackend,
    private val fallbackBackend: IosKeychainBackend = InMemoryKeychainBackend(),
) {
    constructor(
        service: String,
        accessGroup: String? = null,
        allowMissingEntitlementFallback: Boolean = false,
    ) : this(
        service = service,
        accessGroup = accessGroup,
        allowMissingEntitlementFallback = allowMissingEntitlementFallback,
        primaryBackend = SecurityFrameworkKeychainBackend,
        fallbackBackend = InMemoryKeychainBackend(),
    )

    private val lock = PlatformReentrantLock()
    private var usingFallback = false

    init {
        require(service.isNotBlank()) { "Keychain service must not be blank." }
        if (accessGroup != null) require(accessGroup.isNotBlank()) { "Keychain accessGroup must not be blank." }
    }

    /** True if this store switched to its in-memory fallback after encountering `errSecMissingEntitlement` (`-34018`). */
    val isUsingFallback: Boolean
        get() = lock.withLock { usingFallback }

    fun put(account: String, secret: ByteArray) {
        require(account.isNotBlank()) { "Keychain account must not be blank." }
        lock.withLock {
            val status = putOnBackend(activeBackend(), account, secret)
            if (shouldActivateFallback(status)) {
                usingFallback = true
                val fallbackStatus = putOnBackend(fallbackBackend, account, secret)
                checkSuccess(fallbackStatus, "put($account)")
                return
            }
            checkSuccess(status, "put($account)")
        }
    }

    fun putString(account: String, value: String) {
        put(account, value.encodeToByteArray())
    }

    fun get(account: String): ByteArray? {
        require(account.isNotBlank()) { "Keychain account must not be blank." }
        return lock.withLock {
            val result = activeBackend().copyMatching(service, accessGroup, account)
            if (shouldActivateFallback(result.status)) {
                usingFallback = true
                return@withLock unwrapLookup(fallbackBackend.copyMatching(service, accessGroup, account), account)
            }
            unwrapLookup(result, account)
        }
    }

    fun getString(account: String): String? = get(account)?.decodeToString()

    fun contains(account: String): Boolean = get(account) != null

    fun delete(account: String): Boolean {
        require(account.isNotBlank()) { "Keychain account must not be blank." }
        return lock.withLock {
            val status = activeBackend().delete(service, accessGroup, account)
            if (shouldActivateFallback(status)) {
                usingFallback = true
                return@withLock unwrapDelete(fallbackBackend.delete(service, accessGroup, account), "delete($account)")
            }
            unwrapDelete(status, "delete($account)")
        }
    }

    fun deleteAll(): Boolean = lock.withLock {
        val status = activeBackend().deleteAll(service, accessGroup)
        if (shouldActivateFallback(status)) {
            usingFallback = true
            return@withLock unwrapDelete(fallbackBackend.deleteAll(service, accessGroup), "deleteAll()")
        }
        unwrapDelete(status, "deleteAll()")
    }

    private fun activeBackend(): IosKeychainBackend =
        if (usingFallback) fallbackBackend else primaryBackend

    private fun shouldActivateFallback(status: Int): Boolean =
        !usingFallback && allowMissingEntitlementFallback &&
            (status == IosKeychainException.ERR_SEC_MISSING_ENTITLEMENT || status == errSecNotAvailable)

    private fun putOnBackend(backend: IosKeychainBackend, account: String, secret: ByteArray): Int {
        val addStatus = backend.add(service, accessGroup, account, secret)
        if (addStatus != errSecDuplicateItem) return addStatus
        return backend.update(service, accessGroup, account, secret)
    }

    private fun unwrapLookup(result: KeychainLookupResult, account: String): ByteArray? = when (result.status) {
        errSecSuccess -> result.bytes
        errSecItemNotFound -> null
        else -> throw keychainError(result.status, "get($account)")
    }

    private fun unwrapDelete(status: Int, op: String): Boolean = when (status) {
        errSecSuccess -> true
        errSecItemNotFound -> false
        else -> throw keychainError(status, op)
    }

    private fun checkSuccess(status: Int, op: String) {
        if (status != errSecSuccess) throw keychainError(status, op)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal object SecurityFrameworkKeychainBackend : IosKeychainBackend {
    override fun add(service: String, accessGroup: String?, account: String, secret: ByteArray): Int =
        CfScope().use { scope ->
            val entries = baseEntries(scope, service, accessGroup, account) + listOf(
                kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                kSecValueData to scope.data(secret),
            )
            withCfDictionary(entries) { query -> SecItemAdd(query, null) }
        }

    override fun update(service: String, accessGroup: String?, account: String, secret: ByteArray): Int =
        CfScope().use { scope ->
            val queryEntries = baseEntries(scope, service, accessGroup, account)
            val updateEntries = listOf(
                kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                kSecValueData to scope.data(secret),
            )
            withCfDictionary(queryEntries) { query ->
                withCfDictionary(updateEntries) { updates -> SecItemUpdate(query, updates) }
            }
        }

    override fun copyMatching(service: String, accessGroup: String?, account: String): KeychainLookupResult =
        CfScope().use { scope ->
            val entries = baseEntries(scope, service, accessGroup, account) + listOf(
                kSecReturnData to kCFBooleanTrue,
                kSecMatchLimit to kSecMatchLimitOne,
            )
            memScoped {
                val resultVar = alloc<CFTypeRefVar>()
                val status = withCfDictionary(entries) { query -> SecItemCopyMatching(query, resultVar.ptr) }
                val raw = resultVar.value
                val released = if (raw != null) CFBridgingRelease(raw) else null
                if (status != errSecSuccess) return@memScoped KeychainLookupResult(status, null)
                val nsData = released as? NSData
                KeychainLookupResult(status, nsData?.toKeychainByteArray() ?: ByteArray(0))
            }
        }

    override fun delete(service: String, accessGroup: String?, account: String): Int =
        CfScope().use { scope ->
            withCfDictionary(baseEntries(scope, service, accessGroup, account)) { query -> SecItemDelete(query) }
        }

    override fun deleteAll(service: String, accessGroup: String?): Int =
        CfScope().use { scope ->
            val entries = buildList {
                add(kSecClass to kSecClassGenericPassword)
                add(kSecAttrService to scope.string(service))
                if (accessGroup != null) add(kSecAttrAccessGroup to scope.string(accessGroup))
            }
            withCfDictionary(entries) { query -> SecItemDelete(query) }
        }

    private fun baseEntries(
        scope: CfScope,
        service: String,
        accessGroup: String?,
        account: String,
    ): List<Pair<CFTypeRef?, CFTypeRef?>> = buildList {
        add(kSecClass to kSecClassGenericPassword)
        add(kSecAttrService to scope.string(service))
        add(kSecAttrAccount to scope.string(account))
        if (accessGroup != null) add(kSecAttrAccessGroup to scope.string(accessGroup))
    }
}

internal class InMemoryKeychainBackend : IosKeychainBackend {
    private val lock = PlatformReentrantLock()
    private val items = LinkedHashMap<Key, ByteArray>()

    override fun add(service: String, accessGroup: String?, account: String, secret: ByteArray): Int = lock.withLock {
        val key = Key(service, accessGroup, account)
        if (key in items) return errSecDuplicateItem
        items[key] = secret.copyOf()
        errSecSuccess
    }

    override fun update(service: String, accessGroup: String?, account: String, secret: ByteArray): Int = lock.withLock {
        val key = Key(service, accessGroup, account)
        if (key !in items) return errSecItemNotFound
        items[key] = secret.copyOf()
        errSecSuccess
    }

    override fun copyMatching(service: String, accessGroup: String?, account: String): KeychainLookupResult = lock.withLock {
        val stored = items[Key(service, accessGroup, account)] ?: return KeychainLookupResult(errSecItemNotFound, null)
        KeychainLookupResult(errSecSuccess, stored.copyOf())
    }

    override fun delete(service: String, accessGroup: String?, account: String): Int = lock.withLock {
        if (items.remove(Key(service, accessGroup, account)) != null) errSecSuccess else errSecItemNotFound
    }

    override fun deleteAll(service: String, accessGroup: String?): Int = lock.withLock {
        val toRemove = items.keys.filter { it.service == service && it.accessGroup == accessGroup }
        if (toRemove.isEmpty()) return errSecItemNotFound
        toRemove.forEach { items.remove(it) }
        errSecSuccess
    }

    private data class Key(val service: String, val accessGroup: String?, val account: String)
}

@OptIn(ExperimentalForeignApi::class)
private class CfScope : AutoCloseable {
    private val retained = ArrayList<CFTypeRef>()

    fun string(value: String): CFTypeRef = retain(value)

    fun data(bytes: ByteArray): CFTypeRef = retain(bytes.toKeychainNSData())

    private fun retain(value: Any): CFTypeRef {
        val ref = CFBridgingRetain(value)
            ?: throw IosKeychainException(errSecAllocate, "CFBridgingRetain returned null.")
        retained += ref
        return ref
    }

    override fun close() {
        for (i in retained.lastIndex downTo 0) {
            CFRelease(retained[i])
        }
        retained.clear()
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun <T> withCfDictionary(
    entries: List<Pair<CFTypeRef?, CFTypeRef?>>,
    block: (CFDictionaryRef) -> T,
): T {
    val dict = CFDictionaryCreateMutable(
        kCFAllocatorDefault,
        entries.size.convert(),
        kCFTypeDictionaryKeyCallBacks.ptr,
        kCFTypeDictionaryValueCallBacks.ptr,
    ) ?: throw IosKeychainException(errSecAllocate, "Failed to allocate CFDictionary.")
    return try {
        entries.forEach { (key, value) ->
            if (key != null && value != null) CFDictionarySetValue(dict, key, value)
        }
        block(dict)
    } finally {
        CFRelease(dict)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun keychainError(status: Int, operation: String): IosKeychainException {
    val detail = if (status == errSecMissingEntitlement) {
        "Missing keychain entitlement (errSecMissingEntitlement)"
    } else {
        val cfMsg = SecCopyErrorMessageString(status, null)
        (cfMsg?.let { CFBridgingRelease(it) } as? String) ?: "OSStatus=$status"
    }
    return IosKeychainException(status, "Keychain $operation failed ($status): $detail")
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toKeychainNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned -> NSData.dataWithBytes(pinned.addressOf(0), size.convert()) }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toKeychainByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return out
}
