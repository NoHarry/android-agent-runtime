package cc.noharry.agent.androiduse

import cc.noharry.agent.spi.ToolCallContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUseScreenshotAndLoopTest {
    private val device = FakeDevice()
    private val presenter = RecordingPresenter()
    private val lease = AndroidUseLease()

    private fun provider(options: AndroidUseOptions = AndroidUseOptions()) =
        AndroidUseToolProvider(device, presenter, options, lease) { 0L }

    @Test
    fun bothObserveAndActionExposeSymmetricThreeStateIncludeScreenshotSchemaAndValidateValues() = runTest {
        val tools = provider()
        for (descriptor in tools.listTools()) {
            val schema = Json.parseToJsonElement(descriptor.inputSchemaJson).jsonObject
            val prop = schema["properties"]!!.jsonObject["includeScreenshot"]!!.jsonObject
            assertEquals("string", prop.text("type"))
            assertEquals(listOf("auto", "always", "never"), prop["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("auto", prop.text("default"))
        }

        assertEquals(ARGUMENT_INVALID, tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":true}""", TEST_CONTEXT).json().text("code"))
        assertEquals(ARGUMENT_INVALID, tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"sometimes"}""", TEST_CONTEXT).json().text("code"))
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        assertEquals(
            ARGUMENT_INVALID,
            tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"wait","includeScreenshot":false}""", TEST_CONTEXT).json().text("code"),
        )
        assertEquals(
            ARGUMENT_INVALID,
            tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"wait","includeScreenshot":"force"}""", TEST_CONTEXT).json().text("code"),
        )
    }

    @Test
    fun alwaysAndNeverOverrideAutoAcrossObserveAndStalePaths() = runTest {
        val tools = provider()
        val firstNever = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT)
        assertTrue(firstNever.images.isEmpty())
        assertEquals(REASON_EXPLICIT_NEVER, firstNever.observation().text("screenshotReason"))

        val secondAlways = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"always"}""", TEST_CONTEXT)
        assertEquals(1, secondAlways.images.size)
        assertEquals(REASON_EXPLICIT_ALWAYS, secondAlways.observation().text("screenshotReason"))

        val staleNever = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"tap","elementId":"e3","includeScreenshot":"never"}""",
            TEST_CONTEXT,
        )
        assertEquals(STALE_OBSERVATION, staleNever.json().text("code"))
        assertTrue(staleNever.images.isEmpty())

        val staleAlways = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"tap","elementId":"e3","includeScreenshot":"always"}""",
            TEST_CONTEXT,
        )
        assertEquals(STALE_OBSERVATION, staleAlways.json().text("code"))
        assertEquals(1, staleAlways.images.size)

        device.staleHandles = true
        val staleNodeNever = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_4","action":"tap","elementId":"e3","includeScreenshot":"never"}""",
            TEST_CONTEXT,
        )
        assertEquals(STALE_OBSERVATION, staleNodeNever.json().text("code"))
        assertTrue(staleNodeNever.images.isEmpty())
    }

    @Test
    fun alwaysAndNeverOverrideAutoAcrossActionRetryAndFailurePaths() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        device.onSettle = { device.extraNodes = listOf(device.node(9, text = "New", bounds = PixelRect(100, 600, 300, 660), clickable = true)) }
        val actAlways = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"tap","elementId":"e3","includeScreenshot":"always"}""",
            TEST_CONTEXT,
        )
        assertTrue(actAlways.success)
        assertEquals(1, actAlways.images.size)

        device.onSettle = {}
        val actNeverStuck = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_2","action":"tap","elementId":"e3","includeScreenshot":"never"}""",
            TEST_CONTEXT,
        )
        assertTrue(actNeverStuck.success)
        assertEquals(ProgressHint.NO_PROGRESS.wireName, actNeverStuck.json().text("progressHint"))
        assertTrue(actNeverStuck.images.isEmpty())

        device.clickResult = false
        device.strokeResult = false
        val failedNever = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_3","action":"tap","elementId":"e3","includeScreenshot":"never"}""",
            TEST_CONTEXT,
        )
        assertEquals(ACTION_FAILED, failedNever.json().text("code"))
        assertTrue(failedNever.images.isEmpty())

        val failedAlways = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_4","action":"tap","elementId":"e3","includeScreenshot":"always"}""",
            TEST_CONTEXT,
        )
        assertEquals(ACTION_FAILED, failedAlways.json().text("code"))
        assertEquals(1, failedAlways.images.size)
    }

    @Test
    fun internalVisualChangeCheckDoesNotForceAttachJpegToModel() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        val capturesBefore = device.calls.count { it == "capture" }

        device.onSettle = { device.signatureSeed++ }
        val autoVisualChange = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"tap","elementId":"e3","includeScreenshot":"auto"}""",
            TEST_CONTEXT,
        )
        assertTrue(autoVisualChange.success)
        assertEquals("true", autoVisualChange.json().text("changed"))
        assertEquals(VisualChange.CHANGED.wireName, autoVisualChange.json().text("visualChange"))
        assertNull(autoVisualChange.json()["progressHint"])
        assertTrue(autoVisualChange.images.isEmpty())
        assertEquals(capturesBefore, device.calls.count { it == "capture" })
        assertTrue("capture_signature" in device.calls)

        device.onSettle = {}
        tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT)
        launch {
            delay(450)
            device.signatureSeed++
        }
        val lateChange = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_3","action":"tap","elementId":"e3","includeScreenshot":"never"}""",
            TEST_CONTEXT,
        )
        assertEquals("true", lateChange.json().text("changed"))
        assertTrue(lateChange.images.isEmpty())
    }

    @Test
    fun captureFailureIsRecordedClearlyWithoutDroppingObservationElements() = runTest {
        val tools = provider()
        device.captureError = ScreenshotCaptureException("takeScreenshot failed (errorCode=3)")

        val failed = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"always"}""", TEST_CONTEXT)
        assertTrue(failed.success)
        assertTrue(failed.images.isEmpty())
        val obs = failed.observation()
        assertEquals("takeScreenshot failed (errorCode=3)", obs.text("screenshotError"))
        assertTrue(obs.text("screenshot")!!.startsWith(SCREENSHOT_FAILED_PREFIX))
        assertTrue(obs.elements().isNotEmpty())

        device.captureError = null
        device.captureReturnsNull = true
        val unavailable = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"always"}""", TEST_CONTEXT)
        assertTrue(unavailable.success)
        assertTrue(unavailable.images.isEmpty())
        assertEquals(SCREENSHOT_UNAVAILABLE, unavailable.observation().text("screenshot"))
        assertNull(unavailable.observation()["screenshotError"])
    }

    @Test
    fun loopDetectorFlagsNoProgressAndOscillationAndTriggersAutoScreenshot() = runTest {
        val tools = provider()
        device.activityName = "com.example.ScreenA"
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val stuck = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)
        assertEquals("false", stuck.json().text("changed"))
        assertEquals(ProgressHint.NO_PROGRESS.wireName, stuck.json().text("progressHint"))
        assertEquals(1, stuck.images.size)
        assertEquals(ProgressHint.NO_PROGRESS.wireName, stuck.observation().text("screenshotReason"))

        device.onSettle = {
            device.activityName = "com.example.ScreenB"
            device.extraNodes = listOf(device.node(9, text = "Details", bounds = PixelRect(100, 600, 400, 660), clickable = true))
        }
        val toB = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"tap","elementId":"e3"}""", TEST_CONTEXT)
        assertEquals("true", toB.json().text("changed"))
        assertNull(toB.json()["progressHint"])
        assertTrue(toB.images.isEmpty())

        device.onSettle = {
            device.activityName = "com.example.ScreenA"
            device.extraNodes = emptyList()
        }
        val backToA = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_3","action":"key","key":"back"}""", TEST_CONTEXT)
        assertEquals("true", backToA.json().text("changed"))
        assertEquals(ProgressHint.OSCILLATION.wireName, backToA.json().text("progressHint"))
        assertEquals(1, backToA.images.size)
        assertEquals(ProgressHint.OSCILLATION.wireName, backToA.observation().text("screenshotReason"))

        device.onSettle = {
            device.activityName = "com.example.ScreenC"
            device.extraNodes = listOf(device.node(10, text = "Checkout", bounds = PixelRect(100, 600, 400, 660), clickable = true))
        }
        val toC = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_4","action":"tap","elementId":"e3"}""", TEST_CONTEXT)
        assertNull(toC.json()["progressHint"])
        assertTrue(toC.images.isEmpty())
    }

    @Test
    fun loopDetectorIsolatesScopesByRunIdAndDisplayIdWithBoundedLru() {
        val detector = GuiLoopDetector(maxScopes = 3, maxHistoryPerScope = 6)
        val fpA = ObservationFingerprint("ActA", 1L)
        val fpB = ObservationFingerprint("ActB", 2L)

        detector.recordObserve("run-1", 0, fpA)
        assertNull(detector.recordAction("run-1", 0, fpB, changed = true))
        detector.recordObserve("run-2", 0, fpB)
        assertNull(detector.recordAction("run-2", 0, fpA, changed = true))
        assertEquals(ProgressHint.OSCILLATION, detector.recordAction("run-1", 0, fpA, changed = true))

        detector.recordObserve("run-1", 1, fpA)
        assertEquals(ProgressHint.NO_PROGRESS, detector.recordAction("run-1", 1, fpA, changed = false))
        assertNull(detector.recordAction("run-1", 1, fpB, changed = true))

        detector.recordObserve("run-1", 0, fpA)
        detector.recordObserve("run-3", 0, fpA)
        assertEquals(3, detector.scopeCount())
        assertNull(detector.recordAction("run-2", 0, fpA, changed = false))
        assertEquals(3, detector.scopeCount())
    }

    @Test
    fun multiDisplayActionInSameRunDoesNotCrossContaminateLoopHints() = runTest {
        device.displayOverrides[1] = FakeDevice.DisplaySpec(width = 1920, height = 720, activityName = "com.example.ClusterA")
        val tools = provider()
        val ctx = ToolCallContext(sessionId = "s", runId = "run-multi", requestId = "q")

        tools.callTool(ANDROID_OBSERVE, """{"displayId":0}""", ctx)
        tools.callTool(ANDROID_OBSERVE, """{"displayId":1}""", ctx)

        device.onSettle = { device.activityName = "com.example.MainB" }
        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","displayId":0,"action":"tap","elementId":"e3"}""", ctx)

        device.onSettle = {
            device.displayOverrides[1] = FakeDevice.DisplaySpec(width = 1920, height = 720, activityName = "com.example.ClusterB")
        }
        val clusterMove = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","displayId":1,"action":"tap","elementId":"e3"}""", ctx)
        assertNull(clusterMove.json()["progressHint"])
    }
}
