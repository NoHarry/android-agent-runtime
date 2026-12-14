package cc.noharry.agent.androiduse

import android.app.Application
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class AndroidUseGestureDispatchTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun androidPathOfBuildsMultiPointPathAndGestureDescription() {
        val path = GesturePath(
            points = listOf(GesturePoint(100, 120), GesturePoint(300, 200), GesturePoint(450, 520)),
            durationMs = 600L,
        )
        val androidPath = androidPathOf(path)
        val bounds = RectF()
        @Suppress("DEPRECATION")
        androidPath.computeBounds(bounds, true)

        assertFalse(androidPath.isEmpty)
        assertEquals(100f, bounds.left, 0.5f)
        assertEquals(120f, bounds.top, 0.5f)
        assertEquals(450f, bounds.right, 0.5f)
        assertEquals(520f, bounds.bottom, 0.5f)

        val device = AccessibilityAndroidUseDevice(app)
        val gesture = device.gestureOf(displayId = 0, path = path)
        assertEquals(1, gesture.strokeCount)
        assertEquals(600L, gesture.getStroke(0).duration)
    }

    @Test
    @Suppress("DEPRECATION")
    fun longClickChainWalksAncestorsAndMatchesActionListWithoutIsLongClickable() {
        val itemRoot = AccessibilityNodeInfo.obtain().apply {
            isLongClickable = false
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
            setBoundsInScreen(Rect(0, 0, 400, 100))
        }
        val rowContainer = AccessibilityNodeInfo.obtain().apply {
            isLongClickable = false
            setBoundsInScreen(Rect(0, 0, 400, 100))
        }
        val title = AccessibilityNodeInfo.obtain().apply {
            text = "report.pdf"
            isLongClickable = false
            setBoundsInScreen(Rect(20, 20, 300, 80))
        }
        val performed = mutableListOf<Int>()
        Shadows.shadowOf(itemRoot).setOnPerformActionListener { action, _: Bundle? ->
            performed += action
            action == AccessibilityNodeInfo.ACTION_LONG_CLICK
        }
        Shadows.shadowOf(itemRoot).addChild(rowContainer)
        Shadows.shadowOf(rowContainer).addChild(title)

        val device = AccessibilityAndroidUseDevice(app)
        assertTrue(device.longClickChain(title))
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK), performed)
    }

    @Test
    @Suppress("DEPRECATION")
    fun longClickChainReturnsFalseWhenNoAncestorHandlesLongClick() {
        val parent = AccessibilityNodeInfo.obtain().apply { isLongClickable = false }
        val child = AccessibilityNodeInfo.obtain().apply { isLongClickable = false }
        Shadows.shadowOf(parent).addChild(child)

        val device = AccessibilityAndroidUseDevice(app)
        assertFalse(device.longClickChain(child))
    }
}
