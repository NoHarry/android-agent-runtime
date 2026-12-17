package cc.noharry.agent.appserver

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Starts the app's process after a reboot or update only when explicitly enabled by a running host/plugin
 * via [follow], and dispatches system clock/timezone change callbacks. Off by default in `AndroidManifest.xml`.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isClockChange = intent.action == Intent.ACTION_TIME_CHANGED ||
            intent.action == Intent.ACTION_TIMEZONE_CHANGED
        if (!isClockChange) return
        for (listener in clockListeners) {
            runCatching(listener).onFailure { Log.w(TAG, "Clock change listener failed", it) }
        }
    }

    internal companion object {
        private val clockListeners = CopyOnWriteArrayList<() -> Unit>()
        private const val TAG = "BootReceiver"

        fun registerClockListener(listener: () -> Unit) { clockListeners += listener }
        fun clearClockListeners() { clockListeners.clear() }

        /** Enables or disables the manifest receiver to match active host/plugin demand across restarts. */
        fun follow(context: Context, wanted: Boolean) {
            val component = ComponentName(context, BootReceiver::class.java)
            val state = if (wanted) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            runCatching {
                if (context.packageManager.getComponentEnabledSetting(component) != state) {
                    context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                }
            }.onFailure { Log.w(TAG, "Could not set BootReceiver enabled=$wanted: ${it.javaClass.simpleName}") }
        }
    }
}
