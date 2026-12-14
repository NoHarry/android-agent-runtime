package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.platform.DurableFileOps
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
 * and Kotlin/Native coroutine dispatchers.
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
) : AppServerPlatform {
    override fun readAssetOrNull(path: String): ByteArray? {
        val normalized = normalizeAssetPathOrNull(path) ?: return null
        val base = assetBasePath?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        return DurableFileOps.readBytesOrNull("$base/$normalized")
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
                val message = cause.message.orEmpty()
                STORAGE_HINTS.any { hint -> message.contains(hint, ignoreCase = true) }
            }

    private const val MAX_CAUSES = 16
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
