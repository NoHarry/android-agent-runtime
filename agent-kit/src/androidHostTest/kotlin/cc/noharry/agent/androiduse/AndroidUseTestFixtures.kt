package cc.noharry.agent.androiduse

import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class RecordingPresenter : AndroidUsePresenter {
    val events = mutableListOf<String>()
    val previews = mutableListOf<AndroidUseGesturePreview>()
    var gestureDelayMillis = 0L
    var exitDelayMillis = 0L

    override suspend fun onRunStarted(runId: String) {
        events += "onRunStarted"
    }

    override suspend fun beforeCapture() {
        events += "before-capture"
    }

    override suspend fun afterCapture() {
        delay(exitDelayMillis)
        events += "after-capture"
    }

    override suspend fun beforeGesture(preview: AndroidUseGesturePreview) {
        delay(gestureDelayMillis)
        previews += preview
        events += "gesture ${preview.kind} ${preview.x},${preview.y}"
    }

    override suspend fun afterGesture() {
        delay(exitDelayMillis)
        events += "after-gesture"
    }
}

internal class FakeDevice : AndroidUseDevice {
    var foreground = "com.example.music"
    var activityName = "com.example.music.MainActivity"
    var connected = true
    var clickResult = true
    var longClickResult = true
    var longPressTimeoutMs = DEFAULT_LONG_PRESS_TIMEOUT_MILLIS
    var strokeResult = true
    var width = 2560
    var height = 1216
    var rotation = 0
    var displayOverrides = mutableMapOf<Int, DisplaySpec>()
    var systemAreas: List<PixelRect> = emptyList()
    var signatureSeed = 0
    var captureReturnsNull = false
    var captureError: Exception? = null
    var lastPath: GesturePath? = null
    var staleHandles = false
    var strokeDelayMillis = 0L
    var captureDelayMillis = 0L
    var onSettle: () -> Unit = {}
    var customNodes: List<ScreenNode>? = null
    var extraNodes: List<ScreenNode> = emptyList()
    val calls = mutableListOf<String>()

    data class DisplaySpec(
        val width: Int,
        val height: Int,
        val rotation: Int = 0,
        val packageName: String = "com.example.music",
        val activityName: String = "com.example.music.MainActivity",
        val nodes: List<ScreenNode>? = null,
        val systemAreas: List<PixelRect> = emptyList(),
    )

    private val defaultNodes = listOf(
        node(1, text = "下一首", bounds = PixelRect(2200, 300, 2400, 400), clickable = true),
        node(2, text = "晴天", bounds = PixelRect(100, 300, 600, 380)),
        node(3, description = "播放", bounds = PixelRect(1900, 300, 2100, 400), inClickableContext = true),
        node(4, text = "助手", bounds = PixelRect(0, 0, 100, 100), clickable = true, packageName = "com.example.host"),
        node(5, text = "搜索", bounds = PixelRect(100, 100, 800, 180), editable = true),
    )

    override fun isConnected(): Boolean = connected
    override fun ownPackage(): String = "com.example.host"

    override suspend fun readScreen(displayId: Int): ScreenState {
        calls += "read"
        val spec = displayOverrides[displayId]
        val nodes = spec?.nodes ?: ((customNodes ?: defaultNodes) + extraNodes)
        return ScreenState(
            displayId = displayId,
            width = spec?.width ?: width,
            height = spec?.height ?: height,
            packageName = spec?.packageName ?: foreground,
            nodes = nodes,
            systemAreas = spec?.systemAreas ?: systemAreas,
            rotation = spec?.rotation ?: rotation,
            activityName = spec?.activityName ?: activityName,
        )
    }

    fun list(bounds: PixelRect) = node(6, bounds = bounds).copy(scrollable = true, className = "RecyclerView")

    override suspend fun capture(displayId: Int, viewport: AndroidUseViewport): ScreenCapture? {
        delay(captureDelayMillis)
        calls += "capture"
        captureError?.let { throw it }
        if (captureReturnsNull) return null
        val signature = currentSignature()
        return ScreenCapture(byteArrayOf(1, 2, 3), MEDIA_TYPE_JPEG, viewport.logicalWidth, viewport.logicalHeight, signature)
    }

    override suspend fun captureSignature(displayId: Int): ByteArray? {
        delay(captureDelayMillis)
        calls += "capture_signature"
        if (captureReturnsNull || captureError != null) return null
        return currentSignature()
    }

    private fun currentSignature(): ByteArray = ByteArray(TEST_SIGNATURE_PIXELS) { (signatureSeed * TEST_SIGNATURE_STEP).toByte() }

    override fun longPressTimeoutMillis(): Long = longPressTimeoutMs

    override suspend fun click(handle: Int): Boolean = clickResult.also { checkFresh(handle); calls += "click:$handle" }

    override suspend fun longClick(handle: Int): Boolean = longClickResult.also { checkFresh(handle); calls += "longClick:$handle" }

    override suspend fun stroke(displayId: Int, path: GesturePath): Boolean {
        delay(strokeDelayMillis)
        lastPath = path
        calls += "stroke"
        return strokeResult
    }

    override suspend fun setText(handle: Int?, text: String): Boolean = true.also {
        handle?.let(::checkFresh)
        calls += "text:$handle:$text"
    }

    override suspend fun pressKey(key: GlobalKey): Boolean = true.also { calls += "key:${key.wireName}" }

    override suspend fun setProgress(handle: Int, value: Float): Boolean = true.also {
        checkFresh(handle)
        calls += "progress:$handle:$value"
    }

    override suspend fun launchApp(app: String): LaunchOutcome {
        calls += "launch:$app"
        return when (app) {
            "音乐" -> LaunchOutcome.Launched("com.example.music")
            "播放器" -> LaunchOutcome.Ambiguous(listOf("QQ音乐", "酷我音乐"))
            else -> LaunchOutcome.NotFound
        }
    }

    override suspend fun awaitSettled(quietMillis: Long, maxMillis: Long) {
        calls += "settle"
        onSettle()
    }

    private fun checkFresh(handle: Int) {
        if (staleHandles) throw StaleNodeException(handle)
    }

    fun node(
        handle: Int,
        text: String = "",
        description: String = "",
        bounds: PixelRect,
        clickable: Boolean = false,
        inClickableContext: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        className: String = "",
        range: NodeRange? = null,
        packageName: String = "com.example.music",
        viewId: String = "",
        checked: Boolean? = null,
        selected: Boolean = false,
        focused: Boolean = false,
        enabled: Boolean = true,
        expanded: Boolean? = null,
        hint: String = "",
        password: Boolean = false,
        heading: Boolean = false,
        longClickable: Boolean = false,
        inLongClickableContext: Boolean = false,
    ) = ScreenNode(
        handle = handle,
        text = text,
        description = description,
        viewId = viewId,
        packageName = packageName,
        bounds = bounds,
        clickable = clickable,
        inClickableContext = inClickableContext,
        editable = editable,
        scrollable = scrollable,
        className = className,
        range = range,
        checked = checked,
        selected = selected,
        focused = focused,
        enabled = enabled,
        expanded = expanded,
        hint = hint,
        password = password,
        heading = heading,
        longClickable = longClickable,
        inLongClickableContext = inLongClickableContext,
    )
}

internal fun ToolCallResult.json(): JsonObject = Json.parseToJsonElement(resultJson).jsonObject
internal fun ToolCallResult.observation(): JsonObject = json()["observation"]!!.jsonObject
internal fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content
internal fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int
internal fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean
internal fun JsonObject.elements(): List<JsonObject> = this["elements"]!!.jsonArray.map { it.jsonObject }
internal fun JsonObject.contentItems(): List<JsonObject> = this["content"]!!.jsonArray.map { it.jsonObject }
internal fun JsonObject.bounds(): List<Int> = this["bounds"]!!.jsonArray.map { it.jsonPrimitive.int }

internal val TEST_CONTEXT = ToolCallContext(sessionId = "s", runId = "run-1", requestId = "q")
internal val TEST_OTHER_RUN = ToolCallContext(sessionId = "s2", runId = "run-2", requestId = "q2")
internal val TEST_NEXT_TURN = ToolCallContext(sessionId = "s", runId = "run-3", requestId = "q3")

private const val TEST_SIGNATURE_PIXELS = 16
private const val TEST_SIGNATURE_STEP = 40
