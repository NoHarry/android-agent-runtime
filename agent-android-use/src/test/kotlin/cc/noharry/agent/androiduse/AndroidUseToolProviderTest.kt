package cc.noharry.agent.androiduse

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolPrefetchRequest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUseToolProviderTest {
    private val device = FakeDevice()
    private val presenter = RecordingPresenter()
    private var now = 0L
    private val lease = AndroidUseLease()

    private fun provider(options: AndroidUseOptions = AndroidUseOptions()) =
        AndroidUseToolProvider(device, presenter, options, lease) { now }

    @Test
    fun observeAttachesAScreenshotAndElementsInViewportPixels() = runTest {
        val result = provider().callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        assertTrue(result.success)
        assertEquals(listOf("android-use/obs_1.jpg"), result.images.map { it.sourcePath })
        val observation = result.observation()
        assertEquals(COORDINATES_VIEWPORT_PIXELS, observation.text("coordinates"))
        assertEquals(listOf("搜索", "播放", "下一首"), observation.elements().map { it.text("text") ?: it.text("desc") })
        assertEquals(listOf("晴天"), observation.contentItems().map { it.text("text") })
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        assertEquals(viewport.toLogicalRect(PixelRect(2200, 300, 2400, 400)).left, observation.elements()[2].bounds()[0])
        assertEquals(viewport.logicalWidth, observation["image"]!!.jsonObject.int("width"))
        assertEquals(listOf("before-capture", "after-capture"), presenter.events.filter { "capture" in it })
    }

    @Test
    fun tapOnAnElementClicksTheNodeThenReturnsTheNextObservation() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)

        assertTrue(result.success)
        assertTrue("click:1" in device.calls)
        assertFalse("stroke" in device.calls)
        val json = result.json()
        assertEquals("obs_2", json["observation"]!!.jsonObject.text("observationId"))
        assertEquals("false", json.text("changed"))
        assertEquals(ProgressHint.NO_PROGRESS.wireName, json.text("progressHint"))
        assertEquals("e3", json["target"]!!.jsonObject.text("elementId"))
        assertEquals(1, result.images.size)
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val (expectedX, expectedY) = viewport.toLogical(2300, 350)
        assertTrue("gesture TAP $expectedX,$expectedY" in presenter.events)
    }

    @Test
    fun tapFallsBackToAGestureWhenTheNodeRefusesTheClick() = runTest {
        device.clickResult = false
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)

        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val (lx, ly) = viewport.toLogical(2300, 350)
        val (px, py) = viewport.toPhysical(lx, ly)
        assertEquals(GesturePath.tap(px, py, 80), device.lastPath)
    }

    @Test
    fun staleObservationIsRefusedWithAFreshOneAttached() = runTest {
        val tools = provider(AndroidUseOptions(smartScreenshots = false))
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)

        assertFalse(result.success)
        assertEquals(STALE_OBSERVATION, result.json().text("code"))
        assertEquals("obs_3", result.json()["observation"]!!.jsonObject.text("observationId"))
        assertEquals(1, result.images.size)
        assertFalse(device.calls.any { it.startsWith("click") })
    }

    @Test
    fun textOnlyModelGetsElementsInSameLogicalViewportAndNoScreenshot() = runTest {
        val result = provider(AndroidUseOptions(screenshots = false)).callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        assertTrue(result.images.isEmpty())
        assertFalse("capture" in device.calls)
        val observation = result.observation()
        assertEquals(COORDINATES_VIEWPORT_PIXELS, observation.text("coordinates"))
        assertEquals(SCREENSHOT_TEXT_ONLY, observation.text("screenshot"))
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        assertEquals(viewport.toLogicalRect(PixelRect(2200, 300, 2400, 400)).left, observation.elements()[2].bounds()[0])
    }

    @Test
    fun anotherRunWaitsUntilTheHolderGoesIdle() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        now = 1_000
        assertEquals(DEVICE_BUSY, tools.callTool(ANDROID_OBSERVE, "{}", TEST_OTHER_RUN).json().text("code"))
        now = 20_000
        assertTrue(tools.callTool(ANDROID_OBSERVE, "{}", TEST_OTHER_RUN).success)
    }

    @Test
    fun theNextTurnOfTheSameSessionTakesTheScreenAtOnce() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        now = 1_000
        assertTrue(tools.callTool(ANDROID_OBSERVE, "{}", TEST_NEXT_TURN).success)
        assertEquals(DEVICE_BUSY, tools.callTool(ANDROID_OBSERVE, "{}", TEST_OTHER_RUN).json().text("code"))
    }

    @Test
    fun theIdleWaitStartsWhenTheHoldersCallEnds() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        device.onSettle = { now = 15_000 }
        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"key","key":"back"}""", TEST_CONTEXT)

        now = 16_000
        assertEquals(DEVICE_BUSY, tools.callTool(ANDROID_OBSERVE, "{}", TEST_OTHER_RUN).json().text("code"))
        now = 26_000
        assertTrue(tools.callTool(ANDROID_OBSERVE, "{}", TEST_OTHER_RUN).success)
    }

    @Test
    fun aHandleFromAnOlderReadIsStaleNotAnotherNode() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        device.staleHandles = true

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)

        assertFalse(result.success)
        assertEquals(STALE_OBSERVATION, result.json().text("code"))
        assertEquals("obs_2", result.json()["observation"]!!.jsonObject.text("observationId"))
        assertFalse("stroke" in device.calls)
        assertEquals("after-gesture", presenter.events.last { "gesture" in it })
    }

    @Test
    fun closingPresenterCallsRunEvenWhenTheRunIsCancelled() = runTest {
        presenter.exitDelayMillis = 10
        device.strokeDelayMillis = 60_000
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val swipe = """{"observationId":"obs_1","action":"swipe","x":10,"y":10,"toX":200,"toY":10}"""
        val call = launch { tools.callTool(ANDROID_ACTION, swipe, TEST_CONTEXT) }
        delay(1_000)
        call.cancelAndJoin()

        assertEquals("after-gesture", presenter.events.last())
    }

    @Test
    fun aCancelledCaptureStillRestoresTheHost() = runTest {
        presenter.exitDelayMillis = 10
        device.captureDelayMillis = 60_000

        val call = launch { provider().callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT) }
        delay(1_000)
        call.cancelAndJoin()

        assertEquals(listOf("before-capture", "after-capture"), presenter.events.filter { "capture" in it })
    }

    @Test
    fun invalidActionsAreRefusedWithoutTouchingTheScreen() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val swipe = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"swipe","x":1,"y":1}""", TEST_CONTEXT)
        val missing = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e9"}""", TEST_CONTEXT)
        val app = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"launch_app","app":"不存在"}""", TEST_CONTEXT)

        assertEquals(ARGUMENT_INVALID, swipe.json().text("code"))
        assertEquals(ELEMENT_NOT_FOUND, missing.json().text("code"))
        assertEquals(APP_NOT_FOUND, app.json().text("code"))
        val ambiguous = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"launch_app","app":"播放器"}""", TEST_CONTEXT)
        assertEquals(APP_AMBIGUOUS, ambiguous.json().text("code"))
        assertTrue(ambiguous.json().text("message")!!.contains("QQ音乐"))
        assertFalse(device.calls.any { it == "stroke" || it.startsWith("click") })
    }

    @Test
    fun scrollDragsAcrossTheListTowardTheContentWanted() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        val nothing = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"scroll","direction":"down"}""", TEST_CONTEXT)
        assertEquals(NOT_SCROLLABLE, nothing.json().text("code"))

        device.extraNodes = listOf(device.list(PixelRect(200, 400, 1400, 1000)))
        val list = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation()
        val down = tools.callTool(ANDROID_ACTION, """{"observationId":"${list.text("observationId")}","action":"scroll","direction":"down"}""", TEST_CONTEXT)
        assertTrue(down.resultJson, down.success)
        assertTrue(device.lastPath!!.start.y > device.lastPath!!.end.y)
        assertEquals(450L, device.lastPath!!.durationMs)

        val next = down.observation().text("observationId")
        val up = tools.callTool(ANDROID_ACTION, """{"observationId":"$next","action":"scroll","direction":"up"}""", TEST_CONTEXT)
        assertTrue(device.lastPath!!.start.y < device.lastPath!!.end.y)
        val latest = up.observation().text("observationId")
        val noDirection = tools.callTool(ANDROID_ACTION, """{"observationId":"$latest","action":"scroll"}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, noDirection.json().text("code"))
    }

    @Test
    fun launchAppReportsThePackageAndKeyPressesReachTheDevice() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        val launched = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"launch_app","app":"音乐"}""", TEST_CONTEXT)
        val back = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"key","key":"back"}""", TEST_CONTEXT)

        assertEquals("com.example.music", launched.json()["target"]!!.jsonObject.text("package"))
        assertTrue(back.success)
        assertTrue("key:back" in device.calls)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aSlowPresenterNeverHoldsTheActionPastItsBudget() = runTest {
        presenter.gestureDelayMillis = 10_000
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)

        assertTrue(result.success)
        assertTrue(testScheduler.currentTime < 10_000)
    }

    @Test
    fun disconnectedServiceIsReported() = runTest {
        device.connected = false

        val result = provider().callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        assertEquals(SERVICE_NOT_CONNECTED, result.json().text("code"))
        assertTrue(presenter.events.isEmpty())
    }

    @Test
    fun theDockAndStatusBarAreOffLimits() = runTest {
        device.systemAreas = listOf(PixelRect(0, 1100, 2560, 1216))
        val tools = provider()
        val observation = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation()
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val (_, dockY) = viewport.toLogical(100, 1150)

        val tap = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","x":100,"y":$dockY}""", TEST_CONTEXT)

        assertEquals(SYSTEM_AREA_BLOCKED, tap.json().text("code"))
        assertTrue(observation["blockedAreas"]!!.jsonArray.isNotEmpty())
        assertFalse("stroke" in device.calls)
    }

    @Test
    fun aHostMayLetTheAgentReachTheBarsItsOwnWindowsAndRawDescriptions() = runTest {
        device.systemAreas = listOf(PixelRect(0, 1100, 2560, 1216))
        device.extraNodes = listOf(device.node(7, description = """{"action":"收藏","id":3}""", bounds = PixelRect(900, 300, 1100, 400), clickable = true))
        val open = provider(AndroidUseOptions(protectSystemBars = false, observeOwnApp = true, jsonDescriptionActions = false))
        val observation = open.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation()
        val labels = observation.elements().map { it.text("text") ?: it.text("desc") }

        assertTrue(observation["blockedAreas"] == null)
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val (_, dockY) = viewport.toLogical(100, 1150)
        val tap = open.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","x":100,"y":$dockY}""", TEST_CONTEXT)
        assertTrue(tap.success)
        assertTrue("助手" in labels)
        assertTrue("""{"action":"收藏","id":3}""" in labels)
        val guarded = provider().callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation().elements().map { it.text("text") ?: it.text("desc") }
        assertFalse("助手" in guarded)
        assertTrue("收藏" in guarded)
    }

    @Test
    fun theToolsSayTheyAreAFallbackUnlessTheHostSaysOtherwise() = runTest {
        val fallback = provider().listTools()
        val primary = provider(AndroidUseOptions(fallbackOnly = false)).listTools()
        assertTrue(fallback[0].description.startsWith("Android Use, a fallback: look at the screen"))
        assertTrue(fallback[1].description.startsWith("Android Use, a fallback: open an app"))
        assertTrue("draw_path" in fallback[1].description)
        assertTrue("includeScreenshot" in fallback[0].description)
        assertTrue("includeScreenshot" in fallback[1].description)
        assertTrue(primary.none { "search_tools" in it.description })
        assertTrue(primary[1].description.startsWith("Android Use: open an app (launch_app) or go home (key); otherwise one UI action"))
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    @Test
    fun observingOnlyReadsAndActingActs() = runTest {
        val expected = mapOf(ANDROID_OBSERVE to RuntimeEffectKind.READ_ONLY.name, ANDROID_ACTION to RuntimeEffectKind.MUTATING.name)

        assertEquals(expected, provider().listTools().associate { it.name to it.effectKind })
        assertEquals(expected, provider(AndroidUseOptions(fallbackOnly = false)).listTools().associate { it.name to it.effectKind })
    }

    @Test
    fun anotherConversationWaitsAsLongAsTheHoldersProviderSays() = runTest {
        val other = ToolCallContext(sessionId = "other-session", runId = "other-run", requestId = "other-request")
        val third = ToolCallContext(sessionId = "third-session", runId = "third-run", requestId = "third-request")
        provider(AndroidUseOptions(leaseIdleMillis = 1_000)).callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        now += 2_000
        assertTrue(provider().callTool(ANDROID_OBSERVE, "{}", other).success)
        now += 2_000
        assertEquals(DEVICE_BUSY, provider(AndroidUseOptions(leaseIdleMillis = 0)).callTool(ANDROID_OBSERVE, "{}", third).json().text("code"))
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    @Test
    fun bothToolsArePreloadedUnlessTheHostOptsOut() {
        val request = ToolPrefetchRequest("氛围灯在哪里设置", emptyList(), TEST_CONTEXT, maxTools = 24)

        assertEquals(listOf(ANDROID_OBSERVE, ANDROID_ACTION), provider().localToolNames(request))
        assertEquals(emptyList<String>(), provider(AndroidUseOptions(preloadTools = false)).localToolNames(request))
        assertFalse(provider().remotePrefetchEnabled)
    }

    @Test
    fun aPixelOnlyChangeStillCountsAsChanged() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        device.signatureSeed = 1

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"tap","x":100,"y":50}""", TEST_CONTEXT)

        assertEquals("true", result.json().text("changed"))
        assertEquals(VisualChange.CHANGED.wireName, result.json().text("visualChange"))
        assertEquals(true, visuallyChanged(ByteArray(10), ByteArray(10) { if (it < 4) 40 else 0 }))
        assertEquals(false, visuallyChanged(ByteArray(10), ByteArray(10) { if (it < 1) 40 else 0 }))

        val cells = SIGNATURE_WIDTH * SIGNATURE_HEIGHT
        val iconFlip = ByteArray(cells).also { it[72 * SIGNATURE_WIDTH + 128] = 60 }
        assertEquals(false, visuallyChanged(ByteArray(cells), iconFlip))
        assertEquals(true, visuallyChangedNear(ByteArray(cells), iconFlip, PixelRect(1240, 690, 1320, 770), 2560, 1440))
        assertEquals(false, visuallyChangedNear(ByteArray(cells), iconFlip, PixelRect(0, 0, 80, 80), 2560, 1440))
    }

    @Test
    fun longPressByElementTriesAccessibilityLongClickBeforeStroke() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val result = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"long_press","elementId":"e3"}""", TEST_CONTEXT)

        assertTrue(result.success)
        assertTrue("longClick:1" in device.calls)
        assertFalse("stroke" in device.calls)
        assertEquals("e3", result.json()["target"]!!.jsonObject.text("elementId"))
        assertEquals(AndroidUseGesturePreview.Kind.LONG_PRESS, presenter.previews.last().kind)
        assertEquals(800L, presenter.previews.last().durationMs)
    }

    @Test
    fun longPressFallsBackToStrokeWithCustomAndClampedDuration() = runTest {
        device.longClickResult = false
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val fallback = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"long_press","elementId":"e3"}""", TEST_CONTEXT)
        assertTrue(fallback.success)
        assertTrue("longClick:1" in device.calls)
        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val (lx, ly) = viewport.toLogical(2300, 350)
        val (px, py) = viewport.toPhysical(lx, ly)
        assertEquals(GesturePath.tap(px, py, 800L), device.lastPath)

        val custom = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_2","action":"long_press","x":120,"y":80,"durationMs":1500}""",
            TEST_CONTEXT,
        )
        assertTrue(custom.success)
        val (cpx, cpy) = viewport.toPhysical(120, 80)
        assertEquals(GesturePath.tap(cpx, cpy, 1500L), device.lastPath)
        assertEquals(1500L, presenter.previews.last().durationMs)

        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_3","action":"long_press","x":120,"y":80,"durationMs":200}""", TEST_CONTEXT)
        assertEquals(500L, device.lastPath!!.durationMs)

        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_4","action":"long_press","x":120,"y":80,"durationMs":9000}""", TEST_CONTEXT)
        assertEquals(5000L, device.lastPath!!.durationMs)

        val negative = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_5","action":"long_press","x":120,"y":80,"durationMs":-1}""", TEST_CONTEXT)
        val badType = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_5","action":"long_press","x":120,"y":80,"durationMs":"slow"}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, negative.json().text("code"))
        assertEquals(ARGUMENT_INVALID, badType.json().text("code"))
    }

    @Test
    fun longPressDefaultDurationAdaptsToDeviceTimeoutWithinBounds() = runTest {
        device.longPressTimeoutMs = 600L
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"long_press","x":100,"y":60}""", TEST_CONTEXT)
        assertEquals(1200L, device.lastPath!!.durationMs)

        device.longPressTimeoutMs = 1200L
        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"long_press","x":100,"y":60}""", TEST_CONTEXT)
        assertEquals(1500L, device.lastPath!!.durationMs)
    }

    @Test
    fun launchAppKeyAndWaitSucceedOnTurnOneWithoutPriorObservation() = runTest {
        val cases = listOf(
            """{"action":"launch_app","app":"音乐"}""" to "launch:音乐",
            """{"observationId":"","action":"launch_app","app":"音乐"}""" to "launch:音乐",
            """{"action":"key","key":"home"}""" to "key:home",
            """{"observationId":"","action":"key","key":"back"}""" to "key:back",
            """{"action":"wait","durationMs":10}""" to "settle",
            """{"observationId":"","action":"wait","durationMs":10}""" to "settle",
        )
        for ((index, pair) in cases.withIndex()) {
            val (args, expectedCall) = pair
            device.calls.clear()
            val tools = provider()
            val ctx = ToolCallContext(sessionId = "s", runId = "fresh-$index", requestId = "q-$index")

            val result = tools.callTool(ANDROID_ACTION, args, ctx)

            assertTrue(result.resultJson, result.success)
            assertTrue("Expected $expectedCall in ${device.calls}", expectedCall in device.calls)
            assertEquals("true", result.json().text("changed"))
            assertNull(result.json()["progressHint"])
            assertEquals("obs_1", result.observation().text("observationId"))
            assertEquals(1, result.images.size)
            assertEquals(REASON_FIRST_OBSERVATION, result.observation().text("screenshotReason"))
        }
    }

    @Test
    fun launchAppKeyAndWaitSucceedWithOmittedOrStaleObservationId() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val launched = tools.callTool(ANDROID_ACTION, """{"action":"launch_app","app":"音乐"}""", TEST_CONTEXT)
        val keyed = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"key","key":"back"}""", TEST_CONTEXT)
        val waited = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_stale","action":"wait","durationMs":10}""", TEST_CONTEXT)

        assertTrue(launched.resultJson, launched.success)
        assertTrue(keyed.resultJson, keyed.success)
        assertTrue(waited.resultJson, waited.success)
        assertEquals("obs_5", waited.observation().text("observationId"))
    }

    @Test
    fun screenTargetedActionsStillRequireFreshObservationId() = runTest {
        val payloads = listOf(
            """{"action":"tap","x":50,"y":50}""",
            """{"action":"long_press","x":50,"y":50}""",
            """{"action":"swipe","x":10,"y":10,"toX":100,"toY":10}""",
            """{"action":"scroll","direction":"down"}""",
            """{"action":"input_text","text":"hello"}""",
            """{"action":"set_value","elementId":"e1","value":5}""",
            """{"action":"draw_path","points":[{"x":10,"y":10},{"x":40,"y":40}]}""",
        )
        for ((index, payload) in payloads.withIndex()) {
            val tools = provider()
            val ctx = ToolCallContext(sessionId = "s", runId = "guard-$index", requestId = "q-$index")
            val turnOne = tools.callTool(ANDROID_ACTION, payload, ctx)
            assertFalse(turnOne.success)
            assertEquals(STALE_OBSERVATION, turnOne.json().text("code"))

            val stalePayload = payload.replaceFirst("{", """{"observationId":"obs_wrong",""")
            val stale = tools.callTool(ANDROID_ACTION, stalePayload, ctx)
            assertFalse(stale.success)
            assertEquals(STALE_OBSERVATION, stale.json().text("code"))
        }

        val unknown = provider().callTool(ANDROID_ACTION, """{"action":"bogus"}""", TEST_CONTEXT)
        val missing = provider().callTool(ANDROID_ACTION, """{}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, unknown.json().text("code"))
        assertEquals(ARGUMENT_INVALID, missing.json().text("code"))
    }

    @Test
    fun actionSchemaMakesObservationIdOptionalAndDocumentsLongPressDuration() = runTest {
        val actionTool = provider().listTools().single { it.name == ANDROID_ACTION }
        val schema = Json.parseToJsonElement(actionTool.inputSchemaJson).jsonObject
        val required = schema["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("action"), required)
        val props = schema["properties"]!!.jsonObject
        val obsDesc = props["observationId"]!!.jsonObject.text("description").orEmpty()
        assertTrue("launch_app" in obsDesc && "key" in obsDesc && "wait" in obsDesc)
        val durationDesc = props["durationMs"]!!.jsonObject.text("description").orEmpty()
        assertTrue("Long-press" in durationDesc || "long_press" in durationDesc)
    }
}
