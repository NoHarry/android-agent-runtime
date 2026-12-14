package cc.noharry.agent.appserver.server

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.BootReceiver
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Android implementation of [AppServerPlatform] that assembles storage, workspace, assets, dispatchers,
 * switches, and hooks unidirectionally into the common app-server kernel.
 */
@ExperimentalAppServerApi
class AndroidAppServerPlatform(
    context: Context,
    override val storageRootPath: String = defaultAndroidStorageRoot(context.applicationContext),
    override val workspaceRootPath: String = defaultAndroidWorkspaceRoot(context.applicationContext),
    override val strings: AppServerStrings = AppServerStrings.DEFAULT,
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    override val pluginSwitches: PluginSwitches = PreferenceSwitches(context.applicationContext),
    override val hooks: AppServerPlatformHooks = AndroidPlatformHooks(context.applicationContext),
) : AppServerPlatform {
    private val app: Context = context.applicationContext

    override val appVersion: String =
        runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()

    override fun readAssetOrNull(path: String): ByteArray? {
        val normalized = normalizeAssetPathOrNull(path) ?: return null
        return try {
            app.assets.open(normalized).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }
}

/** Android [AppServerPlatformHooks] delegating boot tracking, logging, and storage fault checks to platform APIs. */
internal class AndroidPlatformHooks(private val app: Context) : AppServerPlatformHooks {
    override fun onStartOnBootChanged(enabled: Boolean) {
        BootReceiver.follow(app, enabled)
    }

    override fun logWarning(tag: String, message: String, throwable: Throwable?) {
        try {
            if (throwable != null) Log.w(tag, message, throwable) else Log.w(tag, message)
        } catch (_: RuntimeException) {
            System.err.println("WARN [$tag] $message${throwable?.let { ": $it" }.orEmpty()}")
        }
    }

    override fun logError(tag: String, message: String, throwable: Throwable?) {
        try {
            if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
        } catch (_: RuntimeException) {
            System.err.println("ERROR [$tag] $message${throwable?.let { ": $it" }.orEmpty()}")
        }
    }

    override fun isStorageFailure(error: Throwable): Boolean = ServerFaults.isStorage(error)

    override fun isFatalError(error: Throwable): Boolean = ServerFaults.isFatal(error)

    override fun isVmFailure(error: Throwable): Boolean = ServerFaults.isVmFailure(error)
}

internal class PreferenceSwitches(context: Context) : PluginSwitches {
    private val preferences = context.getSharedPreferences("app_server_plugins", Context.MODE_PRIVATE)

    override fun isOn(id: String): Boolean = preferences.getBoolean(id, true)

    override fun set(id: String, on: Boolean) {
        preferences.edit().putBoolean(id, on).apply()
    }

    override fun forget(id: String) {
        preferences.edit().remove(id).apply()
    }
}

private fun defaultAndroidStorageRoot(app: Context): String =
    File(app.noBackupFilesDir ?: app.filesDir, "app-server").absolutePath

private fun defaultAndroidWorkspaceRoot(app: Context): String =
    File(app.filesDir, "workspace").absolutePath
