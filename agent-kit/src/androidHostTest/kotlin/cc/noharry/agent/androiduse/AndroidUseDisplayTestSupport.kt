package cc.noharry.agent.androiduse

import android.accessibilityservice.GestureDescription
import android.app.Application
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSystemClock

internal data class ConnectedServiceFixture(
    val service: AndroidUseAccessibilityService,
    val shadow: ShadowAccessibilityService,
    val device: AccessibilityAndroidUseDevice,
    val provider: AndroidUseToolProvider,
) {
    fun close() {
        AndroidUseServiceHolder.detach(service)
    }
}

internal fun createConnectedServiceFixture(app: Application): ConnectedServiceFixture {
    ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    val service = Robolectric.buildService(AndroidUseAccessibilityService::class.java).create().get()
    AndroidUseServiceHolder.attach(service)
    val shadow = Shadows.shadowOf(service)
    val device = AccessibilityAndroidUseDevice(app)
    val provider = AndroidUseToolProvider(
        device = device,
        presenter = AndroidUsePresenter.None,
        options = AndroidUseOptions(screenshots = false),
        lease = AndroidUseLease(),
        nowMillis = { 0L },
    )
    return ConnectedServiceFixture(service, shadow, device, provider)
}

internal fun ensureSecondaryDisplay(app: Application, targetDisplayId: Int): Int {
    val displayManager = app.getSystemService(DisplayManager::class.java)!!
    while (displayManager.getDisplay(targetDisplayId) == null) {
        val added = ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi")
        if (added >= targetDisplayId) break
    }
    assertNotNull("Expected display $targetDisplayId to exist", displayManager.getDisplay(targetDisplayId))
    return targetDisplayId
}

@Suppress("DEPRECATION")
internal fun applicationWindow(
    packageName: String,
    text: String,
    bounds: Rect = Rect(20, 20, 220, 120),
): AccessibilityWindowInfo {
    val root = AccessibilityNodeInfo.obtain().apply {
        this.packageName = packageName
        this.text = text
        isVisibleToUser = true
        isClickable = true
        setBoundsInScreen(bounds)
    }
    val window = AccessibilityWindowInfo.obtain()
    Shadows.shadowOf(window).apply {
        setType(AccessibilityWindowInfo.TYPE_APPLICATION)
        setActive(true)
        setBoundsInScreen(Rect(0, 0, 1920, 1080))
        setRoot(root)
    }
    return window
}

/** Runs [block] while completing the single gesture it dispatches, returning both the result and gesture. */
internal suspend fun <T> CoroutineScope.runCompletingGesture(
    shadow: ShadowAccessibilityService,
    block: suspend () -> T,
): Pair<T, GestureDescription> {
    val before = shadow.gesturesDispatched.size
    val result = async(Dispatchers.Default) { block() }
    val dispatch = withTimeout(5_000L) {
        while (shadow.gesturesDispatched.size <= before) {
            delay(10L)
        }
        shadow.gesturesDispatched.last()
    }
    dispatch.callback().onCompleted(dispatch.description())
    return result.await() to dispatch.description()
}
