package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.IosKeychainStore
import cc.noharry.agent.runtime.log.store.IosCommitBatch
import cc.noharry.agent.runtime.log.store.IosLogSchema
import cc.noharry.agent.runtime.log.store.IosLogStorage
import cc.noharry.agent.runtime.log.store.IosLogStorageFactory
import cc.noharry.agent.runtime.log.store.IosSqliteException
import cc.noharry.agent.runtime.log.store.IosStorageCorruptException
import cc.noharry.agent.transport.DarwinHttpTransport
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask

/**
 * iOS implementation of [AppServerPlatform] backed by Foundation sandbox paths, [NSBundle] asset lookup,
 * Format 4 native SQLite/CAS [IosLogStorage], Apple Keychain [IosKeychainStore], and
 * `ASWebAuthenticationSession`-ready interactive auth hooks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@ExperimentalAppServerApi
class IosAppServerPlatform(
    override val storageRootPath: String = defaultIosStorageRootPath(),
    override val workspaceRootPath: String = defaultIosWorkspaceRootPath(),
    override val strings: AppServerStrings = AppServerStrings.DEFAULT,
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    override val appVersion: String = defaultIosAppVersion(),
    override val pluginSwitches: PluginSwitches = InMemoryPluginSwitches(),
    override val hooks: AppServerPlatformHooks = IosPlatformHooks,
    private val assetBasePath: String? = NSBundle.mainBundle.resourcePath,
    val authSessionLauncher: IosAuthSessionLauncher = AsWebAuthenticationSessionLauncher(),
    val logStorageFactory: IosLogStorageFactory = IosLogStorage.DefaultFactory,
    val keychainStore: IosKeychainStore = IosKeychainStore(service = defaultIosKeychainService()),
) : AppServerPlatform {
    override fun readAssetOrNull(path: String): ByteArray? {
        val normalized = normalizeAssetPathOrNull(path) ?: return null
        val base = assetBasePath?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        return DurableFileOps.readBytesOrNull("$base/$normalized")
    }

    /** Creates [storageRootPath] and [workspaceRootPath] on disk when absent. */
    fun ensureDirectories() {
        DurableFileOps.mkdirs(storageRootPath)
        DurableFileOps.mkdirs(workspaceRootPath)
    }

    /** Path to the Format 4 SQLite session log database under [storageRootPath]. */
    fun databasePath(): String = IosLogSchema.databasePathInRoot(storageRootPath)

    /** Path to the Format 4 CAS blobs directory paired with [databasePath]. */
    fun blobsDirectoryPath(): String = IosLogSchema.blobsDirForDatabase(databasePath())

    /** Opens the Format 4 native iOS session log storage rooted at [storageRootPath] via [logStorageFactory]. */
    fun openLogStorage(
        readOnly: Boolean = false,
        init: () -> IosCommitBatch = { IosCommitBatch() },
    ): IosLogStorage = logStorageFactory.open(storageRootPath, readOnly, init)

    /** Creates a streaming [DarwinHttpTransport] configured with the supplied timeouts. */
    fun createHttpTransport(
        connectTimeoutMillis: Long = DEFAULT_CONNECT_TIMEOUT_MILLIS,
        readTimeoutMillis: Long = DEFAULT_READ_TIMEOUT_MILLIS,
    ): HttpTransport = DarwinHttpTransport(connectTimeoutMillis, readTimeoutMillis)

    private companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 10_000L
        private const val DEFAULT_READ_TIMEOUT_MILLIS = 300_000L
    }
}

/** Default iOS platform hooks routing diagnostics through Foundation [NSLog]. */
object IosPlatformHooks : AppServerPlatformHooks {
    override fun logWarning(tag: String, message: String, throwable: Throwable?) {
        val suffix = throwable?.let { ": $it" }.orEmpty()
        NSLog("WARN [%@] %@%@", tag, message, suffix)
    }

    override fun logError(tag: String, message: String, throwable: Throwable?) {
        val suffix = throwable?.let { ": $it" }.orEmpty()
        NSLog("ERROR [%@] %@%@", tag, message, suffix)
    }

    override fun isStorageFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { cause ->
                when (cause) {
                    is IosStorageCorruptException -> true
                    is IosSqliteException -> (cause.errorCode and 0xFF) in SQLITE_STORAGE_CODES
                    else -> {
                        val message = cause.message.orEmpty()
                        STORAGE_HINTS.any { hint -> message.contains(hint, ignoreCase = true) }
                    }
                }
            }

    private const val MAX_CAUSES = 16
    private val SQLITE_STORAGE_CODES = setOf(8, 10, 13)
    private val STORAGE_HINTS = listOf("No space left on device", "Disk quota exceeded", "Read-only file system", "ENOSPC", "EROFS", "EDQUOT")
}

private fun defaultIosStorageRootPath(): String {
    val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String
    val base = support?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }
    return "$base/app-server"
}

private fun defaultIosWorkspaceRootPath(): String {
    val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String
    val base = docs?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }
    return "$base/workspace"
}

private fun defaultIosAppVersion(): String =
    (NSBundle.mainBundle.infoDictionary?.get("CFBundleShortVersionString") as? String).orEmpty()

private fun defaultIosKeychainService(): String =
    (NSBundle.mainBundle.bundleIdentifier?.takeIf { it.isNotBlank() } ?: "cc.noharry.agent.appserver") + ".secrets"
