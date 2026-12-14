package cc.noharry.agent.androiduse

import android.annotation.SuppressLint
import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@SuppressLint("NewApi")
class AndroidUseDisplayGuardApi30Test {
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
    fun existingSecondaryDisplayObserveAndActionDispatchWithDisplayIdOnApi30() = runBlocking {
        assertEquals(Build.VERSION_CODES.R, Build.VERSION.SDK_INT)
        val secondaryId = ensureSecondaryDisplay(app, targetDisplayId = 2)
        fixture.shadow.setWindowsOnDisplay(secondaryId, listOf(applicationWindow("com.example.cluster", "Cluster Nav")))

        val observe = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":$secondaryId}""", TEST_CONTEXT)
        assertTrue(observe.resultJson, observe.success)
        val obs = observe.observation()
        assertEquals(secondaryId, obs["viewport"]!!.jsonObject.int("displayId"))
        assertEquals(listOf("Cluster Nav"), obs.elements().map { it.text("text") })

        val obsId = obs.text("observationId")!!
        val (action, gesture) = runCompletingGesture(fixture.shadow) {
            fixture.provider.callTool(
                ANDROID_ACTION,
                """{"observationId":"$obsId","displayId":$secondaryId,"action":"tap","x":100,"y":60}""",
                TEST_CONTEXT,
            )
        }

        assertTrue(action.resultJson, action.success)
        assertEquals(1, fixture.shadow.gesturesDispatched.size)
        assertEquals(secondaryId, gesture.displayId)
    }

    @Test
    fun nonExistentDisplayIsRejectedCleanlyForObserveAndActionOnApi30() = runBlocking {
        val displayManager = app.getSystemService(DisplayManager::class.java)!!
        assertNull(displayManager.getDisplay(99))

        val observe = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":99}""", TEST_CONTEXT)
        assertFalse(observe.success)
        assertEquals(DISPLAY_NOT_FOUND, observe.json().text("code"))
        assertNull(observe.json()["observation"])

        val action = fixture.provider.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","displayId":99,"action":"tap","x":50,"y":50}""",
            TEST_CONTEXT,
        )
        assertFalse(action.success)
        assertEquals(DISPLAY_NOT_FOUND, action.json().text("code"))
        assertNull(action.json()["observation"])
        assertTrue(fixture.shadow.gesturesDispatched.isEmpty())
    }

    @Test
    fun removedSecondaryDisplayIsRejectedBeforeActionDispatchOnApi30() = runBlocking {
        val secondaryId = ensureSecondaryDisplay(app, targetDisplayId = 2)
        fixture.shadow.setWindowsOnDisplay(secondaryId, listOf(applicationWindow("com.example.cluster", "Cluster Nav")))
        val observe = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":$secondaryId}""", TEST_CONTEXT)
        assertTrue(observe.success)
        val obsId = observe.observation().text("observationId")!!

        ShadowDisplayManager.removeDisplay(secondaryId)

        val action = fixture.provider.callTool(
            ANDROID_ACTION,
            """{"observationId":"$obsId","displayId":$secondaryId,"action":"tap","x":100,"y":60}""",
            TEST_CONTEXT,
        )
        assertFalse(action.success)
        assertEquals(DISPLAY_NOT_FOUND, action.json().text("code"))
        assertTrue(fixture.shadow.gesturesDispatched.isEmpty())
    }

    @Test
    fun defaultDisplayWorksAndDeviceLayerRejectsMissingDisplayOnApi30() = runBlocking {
        fixture.shadow.setWindowsOnDisplay(0, listOf(applicationWindow("com.example.main", "Home")))
        val observe = fixture.provider.callTool(ANDROID_OBSERVE, """{"displayId":0}""", TEST_CONTEXT)
        assertTrue(observe.success)
        val obsId = observe.observation().text("observationId")!!

        val (action, gesture) = runCompletingGesture(fixture.shadow) {
            fixture.provider.callTool(
                ANDROID_ACTION,
                """{"observationId":"$obsId","displayId":0,"action":"tap","x":30,"y":30}""",
                TEST_CONTEXT,
            )
        }
        assertTrue(action.success)
        assertEquals(0, gesture.displayId)

        val readError = runCatching { fixture.device.readScreen(99) }.exceptionOrNull()
        assertTrue(readError is DisplayUnavailableException && readError.code == DISPLAY_NOT_FOUND)
        val strokeError = runCatching { fixture.device.stroke(99, GesturePath.tap(10, 10, 80L)) }.exceptionOrNull()
        assertTrue(strokeError is DisplayUnavailableException && strokeError.code == DISPLAY_NOT_FOUND)
        assertEquals(1, fixture.shadow.gesturesDispatched.size)
    }
}
