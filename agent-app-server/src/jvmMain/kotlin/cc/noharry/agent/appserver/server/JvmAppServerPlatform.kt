package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.platform.DurableFileOps
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import java.sql.SQLException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * JVM implementation of [AppServerPlatform] for desktop, CLI, backend, and headless host assemblies.
 * Uses a single-threaded serial [mainDispatcher] by default so no UI toolkit main dispatcher is required.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@ExperimentalAppServerApi
class JvmAppServerPlatform(
    override val storageRootPath: String,
    override val workspaceRootPath: String = storageRootPath,
    override val strings: AppServerStrings = AppServerStrings.DEFAULT,
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    override val appVersion: String = "",
    override val pluginSwitches: PluginSwitches = InMemoryPluginSwitches(),
    override val hooks: AppServerPlatformHooks = JvmPlatformHooks,
    private val assetsRootPath: String? = null,
    private val classLoader: ClassLoader? = JvmAppServerPlatform::class.java.classLoader,
) : AppServerPlatform {
    override fun readAssetOrNull(path: String): ByteArray? {
        val normalized = normalizeAssetPathOrNull(path) ?: return null
        assetsRootPath?.let { root ->
            val rootDir = File(root).canonicalFile
            val target = File(rootDir, normalized).canonicalFile
            val insideRoot = target.path == rootDir.path || target.path.startsWith(rootDir.path + File.separator)
            if (insideRoot && target.isFile) {
                return DurableFileOps.readBytesOrNull(target.path)
            }
        }
        return classLoader?.getResourceAsStream(normalized)?.use { it.readBytes() }
    }
}

/** Default JVM fault classification and stderr warning/error hooks. */
object JvmPlatformHooks : AppServerPlatformHooks {
    override fun logWarning(tag: String, message: String, throwable: Throwable?) {
        val suffix = throwable?.let { ": $it" }.orEmpty()
        System.err.println("WARN [$tag] $message$suffix")
    }

    override fun logError(tag: String, message: String, throwable: Throwable?) {
        val suffix = throwable?.let { ": $it" }.orEmpty()
        System.err.println("ERROR [$tag] $message$suffix")
    }

    override fun isFatalError(error: Throwable): Boolean = error is VirtualMachineError || error is LinkageError

    override fun isVmFailure(error: Throwable): Boolean = error is VirtualMachineError && error !is StackOverflowError

    @OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
    override fun isStorageFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { cause ->
                when {
                    cc.noharry.agent.runtime.AppServerTranscriptAccess.isLogStorageFailure(cause) -> true
                    cause is SQLException -> (cause.errorCode and 0xFF) in SQLITE_STORAGE_CODES
                    cause is FileSystemException -> cause.reason in OS_STORAGE_TEXT
                    cause is IOException -> cause.message.orEmpty().let { msg ->
                        msg in OS_STORAGE_TEXT || ERRNO_TEXT.containsMatchIn(msg)
                    }
                    else -> false
                }
            }

    private const val MAX_CAUSES = 16
    private val SQLITE_STORAGE_CODES = setOf(8, 10, 13)
    private val OS_STORAGE_TEXT = setOf("No space left on device", "Disk quota exceeded", "Read-only file system", "I/O error", "Input/output error")
    private val ERRNO_TEXT = Regex("""(?:^|: )(?:ENOSPC|EDQUOT|EROFS|EIO) \(""")
}
