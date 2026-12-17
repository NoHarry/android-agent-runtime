package cc.noharry.agent.androiduse

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * The accessibility service behind Android Use.
 *
 * The host enables it ([AndroidUseAccessibility.enable]); [AndroidUseToolProvider] drives it. Window
 * events time the "screen settled" wait after an action and record the latest window class per package;
 * nothing is read until a tool asks.
 */
class AndroidUseAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AndroidUseServiceHolder.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        AndroidUseServiceHolder.markEvent(SystemClock.uptimeMillis())
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim().orEmpty()
            val cls = event.className?.toString()?.trim().orEmpty()
            if (pkg.isNotEmpty() && cls.isNotEmpty() && isActivityCandidate(cls)) {
                AndroidUseServiceHolder.recordWindowClass(pkg, cls)
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        AndroidUseServiceHolder.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AndroidUseServiceHolder.detach(this)
        super.onDestroy()
    }
}

private fun isActivityCandidate(className: String): Boolean =
    !className.startsWith("android.widget.") && !className.startsWith("android.view.")

/** The connected service, if any, when the screen last changed, and latest window class per package. */
internal object AndroidUseServiceHolder {
    @Volatile
    var service: AndroidUseAccessibilityService? = null
        private set

    @Volatile
    var lastEventAtMillis: Long = 0L
        private set

    private val windowClasses = LinkedHashMap<String, String>(16, 0.75f, true)

    fun attach(connected: AndroidUseAccessibilityService) {
        service = connected
    }

    fun detach(disconnected: AndroidUseAccessibilityService) {
        if (service === disconnected) service = null
    }

    fun markEvent(uptimeMillis: Long) {
        lastEventAtMillis = uptimeMillis
    }

    @Synchronized
    fun recordWindowClass(packageName: String, className: String) {
        windowClasses[packageName] = className
        while (windowClasses.size > MAX_TRACKED_PACKAGES) {
            val eldest = windowClasses.entries.iterator().next().key
            windowClasses.remove(eldest)
        }
    }

    @Synchronized
    fun activityFor(packageName: String): String =
        if (packageName.isBlank()) "" else windowClasses[packageName].orEmpty()
}

private const val MAX_TRACKED_PACKAGES = 64
