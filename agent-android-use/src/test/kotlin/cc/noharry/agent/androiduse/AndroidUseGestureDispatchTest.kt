package cc.noharry.agent.androiduse

import android.app.Application
import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
}
