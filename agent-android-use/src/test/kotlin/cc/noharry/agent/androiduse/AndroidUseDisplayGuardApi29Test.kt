package cc.noharry.agent.androiduse

import android.app.Application
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class AndroidUseDisplayGuardApi29Test {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var fixture: ConnectedServiceFixture

    @Before
    fun setUp() {
        fixture = createConnectedServiceFixture(app)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun secondaryDisplayObserveIsRejectedOnApi29() = runBlocking {
        assertEquals(Build.VERSION_CODES.Q, Build.VERSION.SDK_INT)
        val secondaryId = ensureSecondaryDisplay(app, targetDisplayId = 2)

        val result = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":$secondaryId}""", TEST_CONTEXT)

        assertFalse(result.success)
        val json = result.json()
        assertEquals(UNSUPPORTED_DISPLAY, json.text("code"))
        assertTrue(json.text("message").orEmpty().contains("API 30"))
        assertNull(json["observation"])
        assertTrue(fixture.shadow.gesturesDispatched.isEmpty())
    }

    @Test
    fun secondaryDisplayActionIsRejectedOnApi29WithoutDispatchingOnDefaultDisplay() = runBlocking {
        val secondaryId = ensureSecondaryDisplay(app, targetDisplayId = 2)
        fixture.shadow.setWindows(listOf(applicationWindow("com.example.main", "Main Button")))
        val mainObserve = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":0}""", TEST_CONTEXT)
        assertTrue(mainObserve.success)
        val mainObsId = mainObserve.observation().text("observationId")!!

        val tap = fixture.provider.callTool(
            ANDROID_ACTION,
            """{"observationId":"$mainObsId","displayId":$secondaryId,"action":"tap","x":50,"y":50}""",
            TEST_CONTEXT,
        )
        val swipe = fixture.provider.callTool(
            ANDROID_ACTION,
            """{"observationId":"$mainObsId","displayId":$secondaryId,"action":"swipe","x":10,"y":10,"toX":80,"toY":80}""",
            TEST_CONTEXT,
        )

        assertFalse(tap.success)
        assertEquals(UNSUPPORTED_DISPLAY, tap.json().text("code"))
        assertNull(tap.json()["observation"])
        assertFalse(swipe.success)
        assertEquals(UNSUPPORTED_DISPLAY, swipe.json().text("code"))
        assertTrue("Secondary-display action must never dispatch onto default display 0", fixture.shadow.gesturesDispatched.isEmpty())
    }

    @Test
    fun defaultDisplayObserveAndActionWorkNormallyOnApi29() = runBlocking {
        fixture.shadow.setWindows(listOf(applicationWindow("com.example.main", "Play")))

        val observe = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":0}""", TEST_CONTEXT)
        assertTrue(observe.resultJson, observe.success)
        val obs = observe.observation()
        assertEquals(0, obs["viewport"]!!.jsonObject.int("displayId"))
        assertEquals(listOf("Play"), obs.elements().map { it.text("text") })

        val obsId = obs.text("observationId")!!
        val (action, gesture) = runCompletingGesture(fixture.shadow) {
            fixture.provider.callTool(
                ANDROID_ACTION,
                """{"observationId":"$obsId","displayId":0,"action":"tap","x":40,"y":40}""",
                TEST_CONTEXT,
            )
        }

        assertTrue(action.resultJson, action.success)
        assertEquals(1, fixture.shadow.gesturesDispatched.size)
        assertEquals(1, gesture.strokeCount)
    }

    @Test
    fun deviceLayerRefusesSecondaryDisplayReadAndGestureOnApi29() = runBlocking {
        val secondaryId = ensureSecondaryDisplay(app, targetDisplayId = 2)
        val path = GesturePath.tap(100, 100, 80L)

        val gestureError = assertThrows(DisplayUnavailableException::class.java) {
            fixture.device.gestureOf(secondaryId, path)
        }
        assertEquals(UNSUPPORTED_DISPLAY, gestureError.code)

        val readError = runCatching { fixture.device.readScreen(secondaryId) }.exceptionOrNull()
        assertTrue(readError is DisplayUnavailableException && readError.code == UNSUPPORTED_DISPLAY)

        val strokeError = runCatching { fixture.device.stroke(secondaryId, path) }.exceptionOrNull()
        assertTrue(strokeError is DisplayUnavailableException && strokeError.code == UNSUPPORTED_DISPLAY)
        assertTrue(fixture.shadow.gesturesDispatched.isEmpty())
    }
}
