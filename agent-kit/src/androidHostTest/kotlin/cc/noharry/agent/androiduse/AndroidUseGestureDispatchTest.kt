package cc.noharry.agent.androiduse

import android.app.Application
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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

    @Test
    fun failedRefreshThrowsStaleNodeExceptionForTapAndLongPressWithZeroStrokes() = runTest {
        val accessibilityDevice = AccessibilityAndroidUseDevice(app)
        val staleNode = TrackingAccessibilityNodeInfo(refreshOk = false, clickableFlag = true, longClickableFlag = true)

        assertThrows(StaleNodeException::class.java) { accessibilityDevice.clickChain(staleNode, handle = 42) }
        assertThrows(StaleNodeException::class.java) { accessibilityDevice.longClickChain(staleNode, handle = 42) }

        val delegate = FakeDevice()
        var strokes = 0
        val refreshFailingDevice = object : AndroidUseDevice by delegate {
            override suspend fun click(handle: Int): Boolean = accessibilityDevice.clickChain(staleNode, handle)
            override suspend fun longClick(handle: Int): Boolean = accessibilityDevice.longClickChain(staleNode, handle)
            override suspend fun stroke(displayId: Int, path: GesturePath): Boolean {
                strokes += 1
                return delegate.stroke(displayId, path)
            }
        }
        val tools = AndroidUseToolProvider(refreshFailingDevice, RecordingPresenter(), AndroidUseOptions(screenshots = false), AndroidUseLease()) { 0L }
        val obs1 = tools.callTool(ANDROID_OBSERVE, "{}", TEST_CONTEXT).observation().text("observationId")

        val tapResult = tools.callTool(ANDROID_ACTION, """{"observationId":"$obs1","action":"tap","elementId":"e3"}""", TEST_CONTEXT)
        assertFalse(tapResult.success)
        assertEquals(STALE_OBSERVATION, tapResult.json().text("code"))
        assertEquals("obs_2", tapResult.observation().text("observationId"))

        val longPressResult = tools.callTool(ANDROID_ACTION, """{"observationId":"obs_2","action":"long_press","elementId":"e3"}""", TEST_CONTEXT)
        assertFalse(longPressResult.success)
        assertEquals(STALE_OBSERVATION, longPressResult.json().text("code"))
        assertEquals("obs_3", longPressResult.observation().text("observationId"))
        assertEquals(0, strokes)
    }

    @Test
    fun acquiredAncestorsAreRecycledOnApiBelow33WhileStartNodeIsPreserved() {
        val device = AccessibilityAndroidUseDevice(app)
        val longClickRoot = TrackingAccessibilityNodeInfo(
            actions = listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK),
            handledActions = setOf(AccessibilityNodeInfo.ACTION_LONG_CLICK),
        )
        val longClickMid = TrackingAccessibilityNodeInfo(parentNode = longClickRoot)
        val longClickStart = TrackingAccessibilityNodeInfo(parentNode = longClickMid)

        assertTrue(device.longClickChain(longClickStart, handle = 1))
        assertEquals(0, longClickStart.recycleCount)
        assertEquals(1, longClickMid.recycleCount)
        assertEquals(1, longClickRoot.recycleCount)

        val clickRoot = TrackingAccessibilityNodeInfo()
        val clickMid = TrackingAccessibilityNodeInfo(parentNode = clickRoot)
        val clickStart = TrackingAccessibilityNodeInfo(parentNode = clickMid)

        assertFalse(device.clickChain(clickStart, handle = 2))
        assertEquals(0, clickStart.recycleCount)
        assertEquals(1, clickMid.recycleCount)
        assertEquals(1, clickRoot.recycleCount)
    }

    @Test
    @Suppress("DEPRECATION")
    fun accessibilityScreenReaderCapturesLongClickOnlyControlsAndAncestorContext() {
        val root = visibleNode(bounds = Rect(0, 0, 1080, 1920))
        val directLongClick = visibleNode(text = "Hold to delete", bounds = Rect(20, 40, 400, 120), longClickable = true)
        val actionListRow = visibleNode(bounds = Rect(20, 160, 600, 260)).apply {
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
        }
        val nestedLabel = visibleNode(text = "report.pdf", bounds = Rect(40, 180, 500, 240))
        val regularClick = visibleNode(text = "Open", bounds = Rect(20, 300, 300, 380), clickable = true)
        Shadows.shadowOf(actionListRow).addChild(nestedLabel)
        Shadows.shadowOf(root).addChild(directLongClick)
        Shadows.shadowOf(root).addChild(actionListRow)
        Shadows.shadowOf(root).addChild(regularClick)

        val nodes = mutableListOf<ScreenNode>()
        AccessibilityScreenReader(ownPackage = "com.example.host").walk(root, nodes, HashMap())
        val selected = selectElements(nodes, ownPackage = "com.example.host")
        val elements = elementIds(selected)
        val viewport = AndroidUseViewport.forDisplay(1080, 1920)
        val state = ScreenState(displayId = 0, width = 1080, height = 1920, packageName = "com.example.files", nodes = nodes)
        val obs = Observation(
            id = "obs_1", state = state, viewport = viewport, capture = null, visualSignature = null,
            elements = elements, elementsTruncated = false, content = emptyList(), contentTruncated = false,
            coverage = state.evaluateSemanticCoverage(selected, ContentProjection(emptyList(), false), "com.example.host", AndroidUseOptions()),
            fingerprint = computeObservationFingerprint(state, viewport, elements, emptyList()),
            screenshotNote = SCREENSHOT_TEXT_ONLY, screenshotReason = REASON_TEXT_ONLY,
        )
        val jsonElements = obs.toJson().elements()

        val holdEl = jsonElements.single { it.text("text") == "Hold to delete" }
        assertNotNull(holdEl.text("id"))
        assertEquals(true, holdEl.bool("longClickable"))
        assertNull(holdEl["clickable"])

        val nestedEl = jsonElements.single { it.text("text") == "report.pdf" }
        assertNotNull(nestedEl.text("id"))
        assertEquals(true, nestedEl.bool("longClickable"))
        assertNull(nestedEl["clickable"])

        val openEl = jsonElements.single { it.text("text") == "Open" }
        assertEquals(true, openEl.bool("clickable"))
        assertNull(openEl["longClickable"])
    }

    @Test
    @Suppress("DEPRECATION")
    fun screenReaderWalkPreservesEditableLongClickAndSliderChildrenUnderIdenticalBoundsWrappers() {
        val root = visibleNode(bounds = Rect(0, 0, 1080, 1920))
        val editWrapper = visibleNode(bounds = Rect(20, 40, 600, 120), longClickable = true).apply {
            viewIdResourceName = "com.example.files:id/row"
        }
        val editChild = visibleNode(bounds = Rect(20, 40, 600, 120)).apply {
            viewIdResourceName = "com.example.files:id/entry"
            isEditable = true
        }
        val clickWrapper = visibleNode(text = "Item", bounds = Rect(20, 160, 600, 240), clickable = true)
        val longClickChild = visibleNode(text = "Item", bounds = Rect(20, 160, 600, 240), longClickable = true)
        val sliderWrapper = visibleNode(bounds = Rect(20, 280, 600, 360), longClickable = true).apply {
            contentDescription = "Brightness"
        }
        val sliderChild = visibleNode(bounds = Rect(20, 280, 600, 360)).apply {
            contentDescription = "Brightness"
            className = "android.widget.SeekBar"
            rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 100f, 50f)
        }
        Shadows.shadowOf(editWrapper).addChild(editChild)
        Shadows.shadowOf(clickWrapper).addChild(longClickChild)
        Shadows.shadowOf(sliderWrapper).addChild(sliderChild)
        Shadows.shadowOf(root).addChild(editWrapper)
        Shadows.shadowOf(root).addChild(clickWrapper)
        Shadows.shadowOf(root).addChild(sliderWrapper)

        val nodes = mutableListOf<ScreenNode>()
        AccessibilityScreenReader(ownPackage = "com.example.host").walk(root, nodes, HashMap())
        val selected = selectElements(nodes, ownPackage = "com.example.host")
        val elements = elementIds(selected)

        assertTrue(elements.any { it.id == "row" && it.node.longClickable && !it.node.editable })
        assertTrue(elements.any { it.id == "entry" && it.node.editable })
        assertTrue(elements.any { it.node.text == "Item" && it.node.longClickable })
        assertTrue(elements.any { it.node.description == "Brightness" && it.node.range != null })
    }

    @Suppress("DEPRECATION")
    private fun visibleNode(
        text: String? = null,
        bounds: Rect,
        clickable: Boolean = false,
        longClickable: Boolean = false,
    ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        this.text = text
        packageName = "com.example.files"
        isVisibleToUser = true
        isClickable = clickable
        isLongClickable = longClickable
        setBoundsInScreen(bounds)
    }

    private class TrackingAccessibilityNodeInfo(
        private val parentNode: AccessibilityNodeInfo? = null,
        private val refreshOk: Boolean = true,
        private val clickableFlag: Boolean = false,
        private val longClickableFlag: Boolean = false,
        private val actions: List<AccessibilityAction> = emptyList(),
        private val handledActions: Set<Int> = emptySet(),
    ) : AccessibilityNodeInfo() {
        var recycleCount: Int = 0
            private set

        override fun refresh(): Boolean = refreshOk
        override fun getParent(): AccessibilityNodeInfo? = parentNode
        override fun isClickable(): Boolean = clickableFlag
        override fun isLongClickable(): Boolean = longClickableFlag
        override fun getActionList(): List<AccessibilityAction> = actions
        override fun performAction(action: Int): Boolean = action in handledActions

        @Deprecated("Deprecated in Java")
        override fun recycle() {
            recycleCount += 1
        }
    }
}
