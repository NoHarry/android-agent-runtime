package cc.noharry.agent.androiduse

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUseViewportAndGestureTest {
    private val device = FakeDevice()
    private val presenter = RecordingPresenter()
    private val lease = AndroidUseLease()

    private fun provider(options: AndroidUseOptions = AndroidUseOptions()) =
        AndroidUseToolProvider(device, presenter, options, lease) { 0L }

    @Test
    fun unifiedViewportKeepsIdenticalCoordinatesWithAndWithoutScreenshots() = runTest {
        val tools = provider()
        val withImage = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"always"}""", TEST_CONTEXT)
        val withoutImage = tools.callTool(ANDROID_OBSERVE, """{"includeScreenshot":"never"}""", TEST_CONTEXT)
        val textOnly = provider(AndroidUseOptions(screenshots = false)).callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        assertEquals(1, withImage.images.size)
        assertTrue(withoutImage.images.isEmpty())
        assertTrue(textOnly.images.isEmpty())

        val obsWith = withImage.observation()
        val obsWithout = withoutImage.observation()
        val obsText = textOnly.observation()

        assertEquals(obsWith["viewport"], obsWithout["viewport"])
        assertEquals(obsWith["viewport"], obsText["viewport"])
        assertEquals(obsWith.elements()[2].bounds(), obsWithout.elements()[2].bounds())
        assertEquals(obsWith.elements()[2].bounds(), obsText.elements()[2].bounds())
        assertEquals(obsWith.contentItems()[0].bounds(), obsWithout.contentItems()[0].bounds())

        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"tap","x":250,"y":120,"includeScreenshot":"never"}""", TEST_CONTEXT)
        val (expectedPx, expectedPy) = viewport.toPhysical(250, 120)
        assertEquals(GesturePath.tap(expectedPx, expectedPy, 80), device.lastPath)
        val preview = presenter.previews.last()
        assertEquals(viewport, preview.viewport)
        assertEquals(250, preview.x)
        assertEquals(120, preview.y)
    }

    @Test
    fun orientationRotationUpdatesViewportTriggersAutoCaptureAndMapsCoordinates() = runTest {
        device.width = 1080
        device.height = 2400
        device.rotation = 0
        val tools = provider()
        val portrait = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation()
        val portraitVp = portrait["viewport"]!!.jsonObject
        assertEquals(0, portraitVp.int("rotation"))
        assertTrue(portraitVp.int("logicalHeight") > portraitVp.int("logicalWidth"))

        // Rotate to landscape (90 degrees): same package and rich screen, but viewport changed!
        device.width = 2400
        device.height = 1080
        device.rotation = 90
        val landscapeResult = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)
        assertEquals(1, landscapeResult.images.size)
        val landscape = landscapeResult.observation()
        assertEquals(REASON_VIEWPORT_CHANGED, landscape.text("screenshotReason"))
        val landscapeVp = landscape["viewport"]!!.jsonObject
        assertEquals(90, landscapeVp.int("rotation"))
        assertTrue(landscapeVp.int("logicalWidth") > landscapeVp.int("logicalHeight"))
        assertNotEquals(portraitVp, landscapeVp)

        val expectedViewport = AndroidUseViewport.forDisplay(2400, 1080, rotation = 90)
        tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"tap","x":600,"y":200}""", TEST_CONTEXT)
        val (px, py) = expectedViewport.toPhysical(600, 200)
        assertEquals(GesturePath.tap(px, py, 80), device.lastPath)
        assertEquals(90, presenter.previews.last().viewport.rotation)
    }

    @Test
    fun multiDisplayMaintainsIndependentViewportsAndObservations() = runTest {
        device.displayOverrides[1] = FakeDevice.DisplaySpec(width = 1920, height = 720, rotation = 0)
        val tools = provider()

        val mainObs = tools.callTool(ANDROID_OBSERVE, """{"displayId":0}""", TEST_CONTEXT).observation()
        val clusterObs = tools.callTool(ANDROID_OBSERVE, """{"displayId":1}""", TEST_CONTEXT).observation()

        assertEquals(0, mainObs["viewport"]!!.jsonObject.int("displayId"))
        assertEquals(1, clusterObs["viewport"]!!.jsonObject.int("displayId"))
        assertEquals(2560, mainObs["viewport"]!!.jsonObject.int("physicalWidth"))
        assertEquals(1920, clusterObs["viewport"]!!.jsonObject.int("physicalWidth"))

        val tapCluster = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_2","displayId":1,"action":"tap","x":300,"y":150}""",
            TEST_CONTEXT,
        )
        assertTrue(tapCluster.success)
        val clusterViewport = AndroidUseViewport.forDisplay(1920, 720, displayId = 1)
        assertEquals(clusterViewport, presenter.previews.last().viewport)
        assertEquals(1, presenter.previews.last().displayId)
    }

    @Test
    fun drawPathValidatesPointsCountDurationBoundsAndProtectedZones() = runTest {
        device.systemAreas = listOf(PixelRect(0, 1100, 2560, 1216))
        val tools = provider()
        val obs = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation()
        val vp = obs["viewport"]!!.jsonObject
        val maxW = vp.int("logicalWidth")
        val maxH = vp.int("logicalHeight")

        // Too few points (< 2)
        val onePoint = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[{"x":10,"y":10}]}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, onePoint.json().text("code"))

        // Too many points (> 64)
        val tooManyJson = (0..64).joinToString(",") { """{"x":${10 + it},"y":20}""" }
        val tooMany = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[$tooManyJson]}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, tooMany.json().text("code"))

        // Duration below min and above max
        val tooShort = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[{"x":10,"y":10},{"x":50,"y":50}],"durationMs":20}""", TEST_CONTEXT)
        val tooLong = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[{"x":10,"y":10},{"x":50,"y":50}],"durationMs":6000}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, tooShort.json().text("code"))
        assertEquals(ARGUMENT_INVALID, tooLong.json().text("code"))

        // Out of logical viewport bounds
        val outOfBounds = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[{"x":10,"y":10},{"x":$maxW,"y":50}]}""", TEST_CONTEXT)
        val negative = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_1","action":"draw_path","points":[{"x":-1,"y":10},{"x":50,"y":50}]}""", TEST_CONTEXT)
        assertEquals(ARGUMENT_INVALID, outOfBounds.json().text("code"))
        assertEquals(ARGUMENT_INVALID, negative.json().text("code"))

        // Enters protected system bar (bottom dock)
        val blocked = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"draw_path","points":[{"x":100,"y":100},{"x":100,"y":${maxH - 5}}]}""",
            TEST_CONTEXT,
        )
        assertEquals(SYSTEM_AREA_BLOCKED, blocked.json().text("code"))
        assertFalse("stroke" in device.calls)
    }

    @Test
    fun drawPathBlocksSegmentCrossingProtectedZoneAndDispatchesValidMultiPointPath() = runTest {
        // Protected band across the horizontal middle to verify segment intersection rejection.
        device.systemAreas = listOf(PixelRect(0, 500, 2560, 600))
        val tools = provider()
        tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT)

        val crossing = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"draw_path","points":[{"x":100,"y":50},{"x":100,"y":400}],"durationMs":600}""",
            TEST_CONTEXT,
        )
        assertEquals(SYSTEM_AREA_BLOCKED, crossing.json().text("code"))
        assertFalse("stroke" in device.calls)

        // Valid 4-point polyline staying strictly above the protected band.
        val valid = tools.callTool(
            ANDROID_ACTION,
            """{"observationId":"obs_1","action":"draw_path","points":[{"x":50,"y":40},{"x":120,"y":80},{"x":200,"y":60},{"x":260,"y":120}],"durationMs":750}""",
            TEST_CONTEXT,
        )
        assertTrue(valid.resultJson, valid.success)
        val target = valid.json()["target"]!!.jsonObject
        assertEquals(4, target.int("pointCount"))
        assertEquals(750, target.int("durationMs"))

        val viewport = AndroidUseViewport.forDisplay(2560, 1216)
        val preview = presenter.previews.last()
        assertEquals(AndroidUseGesturePreview.Kind.DRAW_PATH, preview.kind)
        assertEquals(viewport, preview.viewport)
        assertEquals(50, preview.x)
        assertEquals(40, preview.y)
        assertEquals(260, preview.toX)
        assertEquals(120, preview.toY)
        assertEquals(750L, preview.durationMs)
        val previewPath = preview.path!!
        assertEquals(
            listOf(GesturePoint(50, 40), GesturePoint(120, 80), GesturePoint(200, 60), GesturePoint(260, 120)),
            previewPath.points,
        )

        val dispatched = device.lastPath!!
        assertEquals(750L, dispatched.durationMs)
        assertEquals(viewport.toPhysicalPath(previewPath), dispatched)
        assertEquals(4, dispatched.points.size)
    }

    @Test
    fun viewportUsesIndependentScaleXAndScaleY() {
        val vp = AndroidUseViewport(logicalWidth = 500, logicalHeight = 1000, physicalWidth = 1000, physicalHeight = 3000, rotation = 0, displayId = 0)
        assertEquals(0.5, vp.scaleX, 1e-9)
        assertEquals(1.0 / 3.0, vp.scaleY, 1e-9)
        assertEquals(500 to 1500, vp.toPhysical(250, 500))
        assertEquals(250 to 500, vp.toLogical(500, 1500))
        assertEquals(PixelRect(50, 100, 500, 1000), vp.toLogicalRect(PixelRect(100, 300, 1000, 3000)))
    }
}
