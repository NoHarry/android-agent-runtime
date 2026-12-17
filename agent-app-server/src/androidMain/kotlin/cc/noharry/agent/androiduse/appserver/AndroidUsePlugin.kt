package cc.noharry.agent.androiduse.appserver

import android.content.Context
import cc.noharry.agent.androiduse.AndroidUseAccessibility
import cc.noharry.agent.androiduse.AndroidUseOptions
import cc.noharry.agent.androiduse.AndroidUseToolProvider
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.CapabilityRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Canonical Android screen-use plugin bridging `:agent-kit` [AndroidUseToolProvider] and
 * `CapabilityRequests.SET_ANDROID_USE` onto [cc.noharry.agent.appserver.core.AppServer].
 */
@ExperimentalAppServerApi
object AndroidUsePlugin : AppServerPlugin {
    override val pluginId: String = "android-use"
    const val TOOL_SERVER_ID: String = "android_use"

    @Volatile
    private var boundContext: Context? = null

    @Volatile
    internal var running: Boolean = false
        private set

    fun bindContext(context: Context) {
        boundContext = context.applicationContext ?: context
    }

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        running = true
        registrar.addFeatureFlag(ServerFeatures.ANDROID_USE)
        boundContext?.let { ctx ->
            if (androidUseReady(ctx)) {
                registrar.addToolProvider(AndroidUseToolProvider(ctx, options = AndroidUseOptions(screenshots = true, smartScreenshots = true)))
            }
            registrar.addExtensionRoute(
                ExtensionRoute(CapabilityRequests.SET_ANDROID_USE.name, ownerId = pluginId) { raw, _ ->
                    val params = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), raw!!)
                    saveAndroidUseEnabled(ctx, params.on)
                    ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
                },
            )
            applyAndroidUseSwitch(ctx)
        }
    }

    override suspend fun onShutdown() {
        running = false
    }
}

@ExperimentalAppServerApi
fun loadAndroidUseEnabled(context: Context): Boolean =
    (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

@ExperimentalAppServerApi
fun saveAndroidUseEnabled(context: Context, enabled: Boolean) {
    val app = context.applicationContext ?: context
    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    applyAndroidUseSwitch(app, enabled)
}

internal fun applyAndroidUseSwitch(context: Context, enabled: Boolean = loadAndroidUseEnabled(context)): Boolean = when {
    !AndroidUsePlugin.running -> false
    enabled -> AndroidUseAccessibility.enable(context)
    else -> AndroidUseAccessibility.disable(context)
}

internal fun androidUseReady(context: Context): Boolean =
    AndroidUsePlugin.running && loadAndroidUseEnabled(context) && AndroidUseAccessibility.isConnected()

internal fun androidUseState(context: Context): AndroidUseState = when {
    !AndroidUsePlugin.running || !loadAndroidUseEnabled(context) -> AndroidUseState.OFF
    AndroidUseAccessibility.isConnected() -> AndroidUseState.CONNECTED
    AndroidUseAccessibility.isEnabled(context) -> AndroidUseState.WAITING
    else -> AndroidUseState.FAILED
}

@ExperimentalAppServerApi
suspend fun repairAndroidUse(context: Context, gapMillis: Long = 1_000L, waitMillis: Long = 5_000L): Boolean = repairLock.withLock {
    if (AndroidUseAccessibility.isConnected()) return@withLock true
    if (AndroidUseAccessibility.isEnabled(context) && !AndroidUseAccessibility.disable(context)) return@withLock false
    delay(gapMillis)
    if (!AndroidUseAccessibility.enable(context)) return@withLock false
    withTimeoutOrNull(waitMillis) {
        while (!AndroidUseAccessibility.isConnected()) delay(200L)
        true
    } ?: false
}

private val repairLock = Mutex()
private const val PREFS = "app_server_android_use"
private const val KEY_ENABLED = "enabled"
