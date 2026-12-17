package cc.noharry.agent.androiduse

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUseContentAndCoverageTest {
    private val device = FakeDevice()
    private val presenter = RecordingPresenter()
    private val lease = AndroidUseLease()

    private fun provider(options: AndroidUseOptions = AndroidUseOptions()) =
        AndroidUseToolProvider(device, presenter, options, lease) { 0L }

    @Test
    fun staticContentLayerCapturesReadableTextDeduplicatesAndEnforcesBudgets() = runTest {
        device.customNodes = listOf(
            device.node(1, text = "Settings", bounds = PixelRect(40, 40, 400, 100), heading = true),
            device.node(2, text = "17 × 23 = ?", bounds = PixelRect(40, 140, 500, 200)),
            device.node(3, text = "17   ×   23  =  ?", bounds = PixelRect(40, 210, 500, 260)),
            device.node(4, text = "Wi-Fi Connected", bounds = PixelRect(40, 280, 500, 340)),
            device.node(5, text = "Submit", bounds = PixelRect(40, 400, 300, 480), clickable = true),
            device.node(6, text = "Submit", bounds = PixelRect(50, 410, 290, 470)),
            device.node(7, text = "Cancel", bounds = PixelRect(350, 400, 600, 480), clickable = true),
        )
        val obs = provider().callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val content = obs.contentItems()
        assertEquals(listOf("Settings", "17 × 23 = ?", "Wi-Fi Connected"), content.map { it.text("text") })
        assertEquals(true, content[0].bool("heading"))
        assertNull(content[1]["heading"])
        assertEquals(false, obs.bool("contentTruncated"))

        val manyNodes = (1..50).map { i -> device.node(i, text = "Item $i", bounds = PixelRect(10, i * 20, 400, i * 20 + 18)) }
        val itemBounded = selectContent(manyNodes, emptyList(), ownPackage = null, maxItems = 5, maxChars = 10_000)
        assertEquals(5, itemBounded.items.size)
        assertTrue(itemBounded.truncated)

        val longNodes = (1..10).map { i -> device.node(i, text = "Paragraph $i " + "x".repeat(80), bounds = PixelRect(10, i * 20, 400, i * 20 + 18)) }
        val charBounded = selectContent(longNodes, emptyList(), ownPackage = null, maxItems = 40, maxChars = 200)
        assertTrue(charBounded.truncated)
        assertTrue(charBounded.items.sumOf { it.text.length } <= 200)
        assertTrue(charBounded.items.isNotEmpty())
    }

    @Test
    fun passwordTextIsStrictlyRedactedInElementsAndContent() = runTest {
        device.customNodes = listOf(
            device.node(
                1,
                text = "MyTopSecretPass123",
                description = "Password MyTopSecretPass123",
                hint = "Enter password",
                bounds = PixelRect(100, 100, 800, 180),
                editable = true,
                focused = true,
                password = true,
            ),
            device.node(2, text = "", hint = "Confirm password", bounds = PixelRect(100, 200, 800, 280), editable = true, password = true),
            device.node(3, text = "HiddenPin9999", bounds = PixelRect(100, 300, 800, 360), password = true),
        )

        val result = provider().callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT)
        assertFalse("Secret leaked into JSON!", "MyTopSecretPass123" in result.resultJson)
        assertFalse("Hidden PIN leaked into JSON!", "HiddenPin9999" in result.resultJson)

        val obs = result.observation()
        val filledPwd = obs.elements()[0]
        assertEquals(REDACTED_PASSWORD, filledPwd.text("text"))
        assertEquals(REDACTED_PASSWORD, filledPwd.text("desc"))
        assertEquals("Enter password", filledPwd.text("hint"))
        assertEquals(true, filledPwd.bool("editable"))
        assertEquals(true, filledPwd.bool("focused"))
        assertEquals(true, filledPwd.bool("password"))

        val emptyPwd = obs.elements()[1]
        assertNull(emptyPwd["text"])
        assertEquals("Confirm password", emptyPwd.text("hint"))
        assertEquals(true, emptyPwd.bool("password"))
        assertTrue(obs.contentItems().isEmpty())
    }

    @Test
    fun formWidgetStatesAreExposedOnInteractiveElements() = runTest {
        device.customNodes = listOf(
            device.node(1, text = "Remember me", bounds = PixelRect(100, 100, 500, 160), clickable = true, checked = false),
            device.node(2, text = "Notifications", bounds = PixelRect(100, 200, 500, 260), clickable = true, checked = true, selected = true),
            device.node(3, text = "Advanced", bounds = PixelRect(100, 300, 600, 360), clickable = true, expanded = false),
            device.node(4, text = "Details", bounds = PixelRect(100, 400, 600, 460), clickable = true, expanded = true),
            device.node(5, text = "Submit", bounds = PixelRect(100, 500, 400, 570), clickable = true, enabled = false),
            device.node(6, text = "Feed", bounds = PixelRect(100, 600, 800, 1000), scrollable = true),
        )

        val elements = provider().callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation().elements()
        assertEquals(false, elements[0].bool("checked"))
        assertEquals(true, elements[1].bool("checked"))
        assertEquals(true, elements[1].bool("selected"))
        assertEquals(false, elements[2].bool("expanded"))
        assertEquals(true, elements[3].bool("expanded"))
        assertEquals(false, elements[4].bool("enabled"))
        assertEquals(true, elements[5].bool("scrollable"))
    }

    @Test
    fun richWebViewSkipsAutoScreenshot() = runTest {
        val tools = provider()
        val webViewBounds = PixelRect(0, 100, 2560, 1200)
        device.customNodes = listOf(
            device.node(1, bounds = webViewBounds, className = "android.webkit.WebView"),
            device.node(2, text = "Multiply Quiz", bounds = PixelRect(100, 150, 800, 220), heading = true),
            device.node(3, text = "17 × 23 = ?", bounds = PixelRect(100, 260, 800, 330)),
            device.node(4, text = "", hint = "Answer", bounds = PixelRect(100, 380, 800, 460), editable = true),
            device.node(5, text = "Submit", bounds = PixelRect(100, 500, 400, 580), clickable = true),
        )
        assertEquals(1, tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).images.size)

        val richWeb = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        assertTrue(richWeb.images.isEmpty())
        assertEquals(REASON_SEMANTIC_SUFFICIENT, richWeb.observation().text("screenshotReason"))

        device.onSettle = {
            device.customNodes = device.customNodes!!.map { if (it.handle == 3) it.copy(text = "19 × 14 = ?") else it }
        }
        val richAction = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"tap","elementId":"e2"}""", TEST_CONTEXT)
        assertTrue(richAction.images.isEmpty())
        assertEquals("true", richAction.json().text("changed"))
    }

    @Test
    fun opaqueWebViewSurfaceViewAndTextureViewTriggerAutoScreenshot() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        for (cls in listOf("android.webkit.WebView", "SurfaceView", "TextureView")) {
            device.customNodes = listOf(
                device.node(1, text = "Back", bounds = PixelRect(20, 10, 180, 90), clickable = true),
                device.node(2, text = "Canvas", bounds = PixelRect(220, 10, 600, 90), heading = true),
                device.node(3, text = "Save", bounds = PixelRect(2200, 10, 2500, 90), clickable = true),
                device.node(4, bounds = PixelRect(100, 150, 1800, 1100), className = cls),
            )
            val opaque = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
            assertEquals(cls, 1, opaque.images.size)
            assertEquals(REASON_OPAQUE_VISUAL_SURFACE, opaque.observation().text("screenshotReason"))
        }
    }

    @Test
    fun hiddenHostSurfacesAndTinyDecorativeSurfacesDoNotTriggerCapture() = runTest {
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val host = device.ownPackage()
        device.extraNodes = listOf(
            device.node(7, bounds = PixelRect(500, 400, 1200, 1000), className = "SurfaceView", packageName = host),
            device.node(8, bounds = PixelRect(10, 10, 90, 90), className = "TextureView"),
        )
        val repeat = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        assertTrue(repeat.images.isEmpty())

        val visibleHost = provider(AndroidUseOptions(observeOwnApp = true))
        visibleHost.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        assertEquals(1, visibleHost.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).images.size)
    }

    @Test
    fun longClickOnlyControlIsObservedAssignedElementIdAndExposesLongClickableJson() = runTest {
        device.customNodes = listOf(
            device.node(1, text = "Archive", bounds = PixelRect(100, 100, 500, 180), longClickable = true),
            device.node(2, text = "Draft.txt", bounds = PixelRect(100, 220, 500, 300), inLongClickableContext = true),
            device.node(3, text = "Send", bounds = PixelRect(100, 340, 500, 420), clickable = true),
            device.node(4, text = "Read-only status", bounds = PixelRect(100, 460, 500, 520)),
        )

        val obs = provider().callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val elements = obs.elements()
        assertEquals(listOf("Archive", "Draft.txt", "Send"), elements.map { it.text("text") })
        assertEquals(listOf("e1", "e2", "e3"), elements.map { it.text("id") })

        assertEquals(true, elements[0].bool("longClickable"))
        assertNull(elements[0]["clickable"])
        assertEquals(true, elements[1].bool("longClickable"))
        assertNull(elements[1]["clickable"])
        assertEquals(true, elements[2].bool("clickable"))
        assertNull(elements[2]["longClickable"])
        assertEquals(listOf("Read-only status"), obs.contentItems().map { it.text("text") })
    }

    @Test
    fun longClickableWrapperDoesNotHideFullSizeEditableChildAndInputTextSucceeds() = runTest {
        val sharedBounds = PixelRect(100, 100, 800, 180)
        device.customNodes = listOf(
            device.node(1, bounds = sharedBounds, viewId = "com.example.music:id/row", longClickable = true),
            device.node(2, bounds = sharedBounds, viewId = "com.example.music:id/entry", editable = true, inLongClickableContext = true),
        )
        val tools = provider()
        val obs = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val elements = obs.elements()
        assertEquals(listOf("row", "entry"), elements.map { it.text("id") })
        assertEquals(true, elements[0].bool("longClickable"))
        assertNull(elements[0]["editable"])
        assertEquals(true, elements[1].bool("editable"))
        assertEquals(true, elements[1].bool("longClickable"))

        val input = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"${obs.text("observationId")}","action":"input_text","elementId":"entry","text":"hello"}""",
            TEST_CONTEXT,
        )
        assertTrue(input.resultJson, input.success)
        assertTrue("text:2:hello" in device.calls)
    }

    @Test
    fun clickableWrapperDoesNotHideLongClickOnlyChildWithIdenticalBoundsAndLabels() = runTest {
        val sharedBounds = PixelRect(100, 200, 700, 280)
        device.customNodes = listOf(
            device.node(1, text = "Message", bounds = sharedBounds, clickable = true),
            device.node(2, text = "Message", bounds = sharedBounds, inClickableContext = true, longClickable = true),
        )
        val tools = provider()
        val obs = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val elements = obs.elements()
        assertEquals(2, elements.size)
        assertNull(elements[0]["longClickable"])
        assertEquals(true, elements[1].bool("longClickable"))
        assertEquals(true, elements[1].bool("clickable"))

        val longPressId = elements[1].text("id")
        val pressed = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"${obs.text("observationId")}","action":"long_press","elementId":"$longPressId"}""",
            TEST_CONTEXT,
        )
        assertTrue(pressed.resultJson, pressed.success)
        assertTrue("longClick:2" in device.calls)
    }

    @Test
    fun longClickableWrapperDoesNotHideAdjustableSliderAndSetValueWorks() = runTest {
        val sharedBounds = PixelRect(100, 320, 900, 400)
        device.customNodes = listOf(
            device.node(1, description = "Volume", bounds = sharedBounds, longClickable = true),
            device.node(
                2,
                description = "Volume",
                bounds = sharedBounds,
                className = "SeekBar",
                range = NodeRange(0f, 100f, 40f),
                inLongClickableContext = true,
            ),
        )
        val tools = provider()
        val obs = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val elements = obs.elements()
        assertEquals(2, elements.size)
        val slider = elements.single { it["range"] != null }
        assertEquals("slider", slider.text("role"))

        val adjusted = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"${obs.text("observationId")}","action":"set_value","elementId":"${slider.text("id")}","value":75}""",
            TEST_CONTEXT,
        )
        assertTrue(adjusted.resultJson, adjusted.success)
        assertTrue("progress:2:75.0" in device.calls)
    }

    @Test
    fun trulyEquivalentDuplicateNodesStillCollapseToOneElement() = runTest {
        val sharedBounds = PixelRect(100, 100, 400, 180)
        device.customNodes = listOf(
            device.node(
                1,
                text = "Play",
                description = "Play song",
                hint = "Tap to play",
                viewId = "com.example.music:id/play",
                bounds = sharedBounds,
                clickable = true,
                longClickable = true,
            ),
            device.node(
                2,
                text = "Play",
                description = "Play song",
                hint = "Tap to play",
                viewId = "com.example.music:id/play",
                bounds = sharedBounds,
                clickable = true,
                longClickable = true,
            ),
            device.node(
                3,
                text = "Play",
                description = "Play song",
                hint = "Tap to play",
                viewId = "com.example.music:id/play",
                bounds = sharedBounds,
                clickable = true,
                inClickableContext = true,
                longClickable = true,
                inLongClickableContext = true,
            ),
        )
        val obs = provider().callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT).observation()
        val elements = obs.elements()
        assertEquals(1, elements.size)
        assertEquals("play", elements.single().text("id"))
    }
}
