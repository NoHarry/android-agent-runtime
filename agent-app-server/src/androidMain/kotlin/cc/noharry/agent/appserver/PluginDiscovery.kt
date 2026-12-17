package cc.noharry.agent.appserver

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import java.lang.reflect.Modifier

/**
 * Discovers [AppServerPlugin] implementations declared via Android manifest `<meta-data>` entries
 * with `android:value="cc.noharry.agent.appserver.plugin"`. Paired with `consumer-proguard-rules.pro`
 * so R8 preserves plugin class names, Kotlin `object` `INSTANCE` fields, and no-arg constructors in release APKs.
 */
@ExperimentalAppServerApi
object PluginDiscovery {
    const val MANIFEST_VALUE: String = "cc.noharry.agent.appserver.plugin"

    /** Returns manifest-declared plugins not already listed in [listedPlugins] and not in [ignoredPlugins]. */
    fun find(
        app: Context,
        listedPlugins: List<AppServerPlugin> = emptyList(),
        ignoredPlugins: Set<String> = emptySet(),
    ): List<AppServerPlugin> {
        val listedIds = listedPlugins.mapTo(hashSetOf()) { it.pluginId }
        return declared(metaData(app), app.classLoader)
            .filter { it.pluginId !in listedIds && it.pluginId !in ignoredPlugins }
    }

    internal fun declared(metaData: Bundle?, loader: ClassLoader): List<AppServerPlugin> {
        val names = metaData?.keySet().orEmpty()
            .filter { metaData?.getString(it) == MANIFEST_VALUE }
            .sorted()
        return names.mapNotNull { load(it, loader) }.distinctBy { it.first }.map { it.second }
    }

    private fun load(name: String, loader: ClassLoader): Pair<String, AppServerPlugin>? = try {
        val type = Class.forName(name, false, loader)
        if (!AppServerPlugin::class.java.isAssignableFrom(type)) {
            Log.w(TAG, "Manifest plugin $name does not implement AppServerPlugin; skipped.")
            null
        } else {
            val instance = type.declaredFields
                .firstOrNull { it.name == KOTLIN_OBJECT_FIELD && Modifier.isStatic(it.modifiers) }
                ?.get(null)
                ?: type.getConstructor().newInstance()
            val plugin = instance as AppServerPlugin
            plugin.pluginId to plugin
        }
    } catch (e: Exception) {
        Log.w(TAG, "Manifest plugin $name could not be instantiated; skipped.", e)
        null
    } catch (e: LinkageError) {
        Log.w(TAG, "Manifest plugin $name could not be loaded; skipped.", e)
        null
    }

    private fun metaData(app: Context): Bundle? = runCatching {
        @Suppress("DEPRECATION")
        app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData
    }.getOrNull()

    private const val KOTLIN_OBJECT_FIELD = "INSTANCE"
    private const val TAG = "PluginDiscovery"
}
