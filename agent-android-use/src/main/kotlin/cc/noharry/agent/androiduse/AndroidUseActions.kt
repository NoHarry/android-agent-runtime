package cc.noharry.agent.androiduse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class AndroidUseAction(val wireName: String) {
    TAP("tap"),
    LONG_PRESS("long_press"),
    SWIPE("swipe"),
    DRAW_PATH("draw_path"),
    SCROLL("scroll"),
    INPUT_TEXT("input_text"),
    SET_VALUE("set_value"),
    KEY("key"),
    LAUNCH_APP("launch_app"),
    WAIT("wait"),
    ;

    /** Actions whose result may only show after the app round-trips to a service (a play/pause icon). */
    fun mayRedrawLate(): Boolean = this == TAP || this == LONG_PRESS || this == SET_VALUE

    companion object {
        fun fromWire(value: String?): AndroidUseAction? = entries.firstOrNull { it.wireName == value }
    }
}

internal fun AndroidUseAction.requiresObservation(): Boolean =
    this != AndroidUseAction.LAUNCH_APP && this != AndroidUseAction.WAIT && this != AndroidUseAction.KEY

internal sealed interface ActionOutcome {
    /**
     * The action ran; [ok] is false when the device refused it. [target] says where it landed (in logical viewport
     * coordinates), and [focus] is the physical display area to watch for a visual change.
     */
    data class Done(val ok: Boolean, val target: JsonObject? = null, val focus: PixelRect? = null) : ActionOutcome

    /** The arguments cannot describe an action on this observation; nothing ran. */
    data class Refused(val code: String, val message: String) : ActionOutcome
}

/** Where a press lands: physical display pixels for dispatch, logical viewport coordinates for preview/result. */
private class PressTarget(val element: ObservedElement?, val displayX: Int, val displayY: Int, val logicalX: Int, val logicalY: Int) {
    fun json(): JsonObject = buildJsonObject {
        element?.let { put("elementId", it.id) }
        put("x", logicalX)
        put("y", logicalY)
    }
}

/** Runs one validated action against the device, showing it through the presenter first in logical viewport coordinates. */
internal class AndroidUseActionRunner(
    private val device: AndroidUseDevice,
    private val presenter: AndroidUsePresenter,
    private val presenterTimeoutMillis: Long = PRESENTER_TIMEOUT_MILLIS,
) {
    var presenterFailures: Int = 0
        private set

    suspend fun perform(action: AndroidUseAction, args: JsonObject, observation: Observation?): ActionOutcome =
        when (action) {
            AndroidUseAction.TAP, AndroidUseAction.LONG_PRESS -> press(action, args, requireNotNull(observation))
            AndroidUseAction.SWIPE -> swipe(args, requireNotNull(observation))
            AndroidUseAction.DRAW_PATH -> drawPath(args, requireNotNull(observation))
            AndroidUseAction.SCROLL -> scroll(args, requireNotNull(observation))
            AndroidUseAction.INPUT_TEXT -> inputText(args, requireNotNull(observation))
            AndroidUseAction.SET_VALUE -> setValue(args, requireNotNull(observation))
            AndroidUseAction.KEY -> key(args)
            AndroidUseAction.LAUNCH_APP -> launch(args)
            AndroidUseAction.WAIT -> wait(args)
        }

    /** Runs a presenter callback within [timeoutMillis]; a failing host never stops the action. */
    suspend fun bounded(timeoutMillis: Long = presenterTimeoutMillis, block: suspend AndroidUsePresenter.() -> Unit) {
        try {
            withTimeoutOrNull(timeoutMillis) { presenter.block() }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            presenterFailures += 1
        }
    }

    /** Closing presenter call run even when the coroutine is cancelled, so the host never stays hidden or mid-gesture. */
    suspend fun boundedOnExit(block: suspend AndroidUsePresenter.() -> Unit) {
        withContext(NonCancellable) { bounded(block = block) }
    }

    private suspend fun <T> gesture(preview: AndroidUseGesturePreview?, block: suspend () -> T): T =
        try {
            preview?.let { bounded { beforeGesture(it) } }
            block()
        } finally {
            boundedOnExit { afterGesture() }
        }

    private suspend fun press(action: AndroidUseAction, args: JsonObject, observation: Observation): ActionOutcome {
        val target = resolvePressTarget(args, observation)
        if (target is PressLookup.Error) return target.refused
        val hit = (target as PressLookup.Found).target
        if (observation.isBlockedPoint(hit.logicalX, hit.logicalY)) return systemAreaRefused()
        val duration = if (action == AndroidUseAction.TAP) {
            TAP_MILLIS
        } else {
            resolveLongPressDuration(args)
                ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "long_press durationMs must be a non-negative integer.")
        }
        val viewport = observation.viewport
        val kind = if (action == AndroidUseAction.TAP) AndroidUseGesturePreview.Kind.TAP else AndroidUseGesturePreview.Kind.LONG_PRESS
        val logicalPath = GesturePath.tap(hit.logicalX, hit.logicalY, duration)
        val preview = AndroidUseGesturePreview(kind, viewport, hit.logicalX, hit.logicalY, hit.logicalX, hit.logicalY, duration, logicalPath)
        val ok = gesture(preview) {
            if (action == AndroidUseAction.TAP) {
                hit.element?.let { device.click(it.node.handle) } == true ||
                    device.stroke(viewport.displayId, GesturePath.tap(hit.displayX, hit.displayY, TAP_MILLIS))
            } else {
                hit.element?.let { device.longClick(it.node.handle) } == true ||
                    device.stroke(viewport.displayId, GesturePath.tap(hit.displayX, hit.displayY, duration))
            }
        }
        return ActionOutcome.Done(ok, hit.json(), around(hit.displayX, hit.displayY))
    }

    private fun resolveLongPressDuration(args: JsonObject): Long? {
        val raw = args["durationMs"] ?: return defaultLongPressMillis()
        if (raw is JsonNull) return defaultLongPressMillis()
        val parsed = args.long("durationMs") ?: return null
        if (parsed < 0L) return null
        return parsed.coerceIn(MIN_LONG_PRESS_MILLIS, MAX_LONG_PRESS_MILLIS)
    }

    private fun defaultLongPressMillis(): Long {
        val scaled = device.longPressTimeoutMillis().coerceIn(0L, MAX_DEFAULT_LONG_PRESS_MILLIS) * 2L
        return maxOf(LONG_PRESS_MILLIS, scaled).coerceIn(LONG_PRESS_MILLIS, MAX_DEFAULT_LONG_PRESS_MILLIS)
    }

    private suspend fun swipe(args: JsonObject, observation: Observation): ActionOutcome {
        val x = args.int("x")
        val y = args.int("y")
        val toX = args.int("toX")
        val toY = args.int("toY")
        if (x == null || y == null || toX == null || toY == null) {
            return ActionOutcome.Refused(ARGUMENT_INVALID, "swipe needs x, y, toX and toY.")
        }
        val viewport = observation.viewport
        if (!viewport.containsLogical(x, y) || !viewport.containsLogical(toX, toY)) {
            return outOfBoundsRefused(viewport)
        }
        val duration = (args.long("durationMs") ?: DEFAULT_SWIPE_MILLIS).coerceIn(MIN_SWIPE_MILLIS, MAX_SWIPE_MILLIS)
        val logicalPath = GesturePath.swipe(x, y, toX, toY, duration)
        if (observation.isBlockedPath(logicalPath)) return systemAreaRefused()
        val physicalPath = viewport.toPhysicalPath(logicalPath)
        val preview = AndroidUseGesturePreview(AndroidUseGesturePreview.Kind.SWIPE, viewport, x, y, toX, toY, duration, logicalPath)
        val ok = gesture(preview) { device.stroke(viewport.displayId, physicalPath) }
        return ActionOutcome.Done(ok, buildJsonObject { put("x", x); put("y", y); put("toX", toX); put("toY", toY) }, pathFocus(physicalPath))
    }

    private suspend fun drawPath(args: JsonObject, observation: Observation): ActionOutcome {
        val parsed = parseDrawPath(args, observation.viewport)
        if (parsed is DrawPathParse.Error) return parsed.refused
        val logicalPath = (parsed as DrawPathParse.Ok).path
        if (observation.isBlockedPath(logicalPath)) return systemAreaRefused()
        val viewport = observation.viewport
        val physicalPath = viewport.toPhysicalPath(logicalPath)
        val preview = AndroidUseGesturePreview(
            kind = AndroidUseGesturePreview.Kind.DRAW_PATH,
            viewport = viewport,
            x = logicalPath.start.x,
            y = logicalPath.start.y,
            toX = logicalPath.end.x,
            toY = logicalPath.end.y,
            durationMs = logicalPath.durationMs,
            path = logicalPath,
        )
        val ok = gesture(preview) { device.stroke(viewport.displayId, physicalPath) }
        val target = buildJsonObject {
            put("pointCount", logicalPath.points.size)
            put("from", buildJsonObject { put("x", logicalPath.start.x); put("y", logicalPath.start.y) })
            put("to", buildJsonObject { put("x", logicalPath.end.x); put("y", logicalPath.end.y) })
            put("durationMs", logicalPath.durationMs)
        }
        return ActionOutcome.Done(ok, target, pathFocus(physicalPath))
    }

    private suspend fun scroll(args: JsonObject, observation: Observation): ActionOutcome {
        val direction = ScrollDirection.fromWire(args.string("direction"))
            ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "scroll needs direction up, down, left or right: where the content you want is.")
        val elementId = args.string("elementId")
        val element = if (elementId != null) {
            observation.element(elementId) ?: return elementNotFound(elementId, observation)
        } else {
            observation.elements.filter { it.node.scrollable }.maxByOrNull { it.node.bounds.width.toLong() * it.node.bounds.height }
                ?: return ActionOutcome.Refused(NOT_SCROLLABLE, "Nothing on screen reports scrolling; drag with swipe instead.")
        }
        val viewport = observation.viewport
        val logicalBounds = viewport.toLogicalRect(element.node.bounds)
        val logicalPath = scrollPath(logicalBounds, direction)
        if (observation.isBlockedPath(logicalPath)) return systemAreaRefused()
        val physicalPath = viewport.toPhysicalPath(logicalPath)
        val preview = AndroidUseGesturePreview(
            AndroidUseGesturePreview.Kind.SWIPE,
            viewport,
            logicalPath.start.x,
            logicalPath.start.y,
            logicalPath.end.x,
            logicalPath.end.y,
            logicalPath.durationMs,
            logicalPath,
        )
        val ok = gesture(preview) { device.stroke(viewport.displayId, physicalPath) }
        return ActionOutcome.Done(ok, buildJsonObject { put("elementId", element.id); put("direction", direction.wireName) }, element.node.bounds)
    }

    private suspend fun inputText(args: JsonObject, observation: Observation): ActionOutcome {
        val text = args.string("text") ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "input_text needs text.")
        val elementId = args.string("elementId")
        val element = observation.element(elementId)
        if (elementId != null && element == null) return elementNotFound(elementId, observation)
        val preview = element?.let { target ->
            val (lx, ly) = observation.viewport.toLogical(target.node.bounds.centerX, target.node.bounds.centerY)
            AndroidUseGesturePreview(AndroidUseGesturePreview.Kind.TYPE, observation.viewport, lx, ly)
        }
        val ok = gesture(preview) { device.setText(element?.node?.handle, text) }
        return ActionOutcome.Done(ok, buildJsonObject { element?.let { put("elementId", it.id) } })
    }

    private suspend fun setValue(args: JsonObject, observation: Observation): ActionOutcome {
        val elementId = args.string("elementId") ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "set_value needs elementId and value.")
        val element = observation.element(elementId) ?: return elementNotFound(elementId, observation)
        val range = element.node.range
            ?: return ActionOutcome.Refused(NOT_ADJUSTABLE, "$elementId reports no range; drag along its bounds with swipe instead.")
        val value = args.double("value")?.toFloat()?.coerceIn(range.min, range.max)
            ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "set_value needs a numeric value.")
        val viewport = observation.viewport
        val logicalBounds = viewport.toLogicalRect(element.node.bounds)
        val fraction = (value - range.min) / (range.max - range.min).coerceAtLeast(MIN_RANGE_SPAN)
        val lx = (logicalBounds.left + (fraction * logicalBounds.width).toInt()).coerceIn(0, viewport.logicalWidth - 1)
        val ly = logicalBounds.centerY.coerceIn(0, viewport.logicalHeight - 1)
        val preview = AndroidUseGesturePreview(AndroidUseGesturePreview.Kind.TAP, viewport, lx, ly)
        val ok = gesture(preview) { device.setProgress(element.node.handle, value) }
        return ActionOutcome.Done(ok, buildJsonObject { put("elementId", element.id); put("value", value) }, element.node.bounds)
    }

    private suspend fun key(args: JsonObject): ActionOutcome {
        val key = GlobalKey.fromWire(args.string("key"))
            ?: return ActionOutcome.Refused(ARGUMENT_INVALID, "key must be back, home, recents or notifications.")
        return ActionOutcome.Done(device.pressKey(key), buildJsonObject { put("key", key.wireName) })
    }

    private suspend fun launch(args: JsonObject): ActionOutcome {
        val app = args.string("app")?.trim().orEmpty()
        if (app.isEmpty()) return ActionOutcome.Refused(ARGUMENT_INVALID, "launch_app needs app (label or package).")
        return when (val outcome = device.launchApp(app)) {
            is LaunchOutcome.Launched -> ActionOutcome.Done(true, buildJsonObject { put("package", outcome.packageName) })
            is LaunchOutcome.Ambiguous -> ActionOutcome.Refused(
                APP_AMBIGUOUS,
                "Several apps match \"$app\": ${outcome.labels.joinToString(", ")}. Call launch_app again with one exact name.",
            )
            LaunchOutcome.NotFound -> ActionOutcome.Refused(APP_NOT_FOUND, "No launchable app matches \"$app\".")
        }
    }

    private suspend fun wait(args: JsonObject): ActionOutcome {
        delay((args.long("durationMs") ?: DEFAULT_WAIT_MILLIS).coerceIn(0, MAX_WAIT_MILLIS))
        return ActionOutcome.Done(true)
    }

    private fun resolvePressTarget(args: JsonObject, observation: Observation): PressLookup {
        val elementId = args.string("elementId")
        if (elementId != null) {
            val element = observation.element(elementId) ?: return PressLookup.Error(elementNotFound(elementId, observation))
            val bounds = element.node.bounds
            val (lx, ly) = observation.viewport.toLogical(bounds.centerX, bounds.centerY)
            val (px, py) = observation.viewport.toPhysical(lx, ly)
            return PressLookup.Found(PressTarget(element, px, py, lx, ly))
        }
        val x = args.int("x")
        val y = args.int("y")
        if (x == null || y == null) {
            return PressLookup.Error(ActionOutcome.Refused(ARGUMENT_INVALID, "tap and long_press need elementId or x and y."))
        }
        if (!observation.viewport.containsLogical(x, y)) return PressLookup.Error(outOfBoundsRefused(observation.viewport))
        val (px, py) = observation.viewport.toPhysical(x, y)
        return PressLookup.Found(PressTarget(null, px, py, x, y))
    }

    private fun parseDrawPath(args: JsonObject, viewport: AndroidUseViewport): DrawPathParse {
        val rawPoints = args["points"] as? JsonArray
            ?: return DrawPathParse.Error(ActionOutcome.Refused(ARGUMENT_INVALID, "draw_path needs a points array of {x, y} waypoints."))
        if (rawPoints.size !in MIN_DRAW_PATH_POINTS..MAX_DRAW_PATH_POINTS) {
            return DrawPathParse.Error(
                ActionOutcome.Refused(ARGUMENT_INVALID, "draw_path needs between $MIN_DRAW_PATH_POINTS and $MAX_DRAW_PATH_POINTS points."),
            )
        }
        val durationRaw = args["durationMs"]
        val durationMs = if (durationRaw == null) {
            DEFAULT_DRAW_PATH_MILLIS
        } else {
            args.long("durationMs") ?: return DrawPathParse.Error(ActionOutcome.Refused(ARGUMENT_INVALID, "durationMs must be an integer."))
        }
        if (durationMs !in MIN_DRAW_PATH_MILLIS..MAX_DRAW_PATH_MILLIS) {
            return DrawPathParse.Error(
                ActionOutcome.Refused(ARGUMENT_INVALID, "draw_path durationMs must be between $MIN_DRAW_PATH_MILLIS and $MAX_DRAW_PATH_MILLIS."),
            )
        }
        val points = ArrayList<GesturePoint>(rawPoints.size)
        for (entry in rawPoints) {
            val obj = entry as? JsonObject ?: return DrawPathParse.Error(ActionOutcome.Refused(ARGUMENT_INVALID, "Each point must be an object with integer x and y."))
            val x = obj.int("x")
            val y = obj.int("y")
            if (x == null || y == null) {
                return DrawPathParse.Error(ActionOutcome.Refused(ARGUMENT_INVALID, "Each point must have integer x and y."))
            }
            if (!viewport.containsLogical(x, y)) return DrawPathParse.Error(outOfBoundsRefused(viewport))
            points += GesturePoint(x, y)
        }
        return DrawPathParse.Ok(GesturePath(points, durationMs))
    }

    private fun elementNotFound(elementId: String, observation: Observation): ActionOutcome.Refused =
        ActionOutcome.Refused(ELEMENT_NOT_FOUND, "No element $elementId in ${observation.id}.")

    private fun outOfBoundsRefused(viewport: AndroidUseViewport): ActionOutcome.Refused =
        ActionOutcome.Refused(
            ARGUMENT_INVALID,
            "Coordinates must lie within the logical viewport [0, ${viewport.logicalWidth}) x [0, ${viewport.logicalHeight}).",
        )

    private fun around(x: Int, y: Int): PixelRect = PixelRect(x - FOCUS_RADIUS, y - FOCUS_RADIUS, x + FOCUS_RADIUS, y + FOCUS_RADIUS)

    private fun pathFocus(path: GesturePath): PixelRect {
        val minX = path.points.minOf { it.x } - FOCUS_RADIUS
        val minY = path.points.minOf { it.y } - FOCUS_RADIUS
        val maxX = path.points.maxOf { it.x } + FOCUS_RADIUS
        val maxY = path.points.maxOf { it.y } + FOCUS_RADIUS
        return PixelRect(minX.coerceAtLeast(0), minY.coerceAtLeast(0), maxX.coerceAtLeast(1), maxY.coerceAtLeast(1))
    }

    private fun systemAreaRefused(): ActionOutcome.Refused =
        ActionOutcome.Refused(
            SYSTEM_AREA_BLOCKED,
            "That point or path enters the status bar or dock (system controls). Use launch_app to open apps and key for back/home.",
        )

    private sealed interface PressLookup {
        data class Found(val target: PressTarget) : PressLookup
        data class Error(val refused: ActionOutcome.Refused) : PressLookup
    }

    private sealed interface DrawPathParse {
        data class Ok(val path: GesturePath) : DrawPathParse
        data class Error(val refused: ActionOutcome.Refused) : DrawPathParse
    }
}

internal const val MIN_DRAW_PATH_POINTS = 2
internal const val MAX_DRAW_PATH_POINTS = 64
internal const val MIN_DRAW_PATH_MILLIS = 50L
internal const val MAX_DRAW_PATH_MILLIS = 5_000L
internal const val DEFAULT_DRAW_PATH_MILLIS = 500L

private const val TAP_MILLIS = 80L
private const val FOCUS_RADIUS = 40
private const val MIN_RANGE_SPAN = 1e-6f
private const val LONG_PRESS_MILLIS = 800L
private const val MIN_LONG_PRESS_MILLIS = 500L
private const val MAX_LONG_PRESS_MILLIS = 5_000L
private const val MAX_DEFAULT_LONG_PRESS_MILLIS = 1_500L
private const val DEFAULT_SWIPE_MILLIS = 300L
private const val SCROLL_SPAN = 0.6
private const val SCROLL_MILLIS = 450L
private const val MIN_SWIPE_MILLIS = 100L
private const val MAX_SWIPE_MILLIS = 3_000L
private const val DEFAULT_WAIT_MILLIS = 1_000L
private const val MAX_WAIT_MILLIS = 5_000L

/** Where the content the model wants is; the finger moves the other way. */
internal enum class ScrollDirection(val wireName: String) {
    UP("up"),
    DOWN("down"),
    LEFT("left"),
    RIGHT("right"),
    ;

    companion object {
        fun fromWire(value: String?): ScrollDirection? = entries.firstOrNull { it.wireName == value }
    }
}

/** The logical drag path that brings [direction]'s content into [bounds]: centred, across [SCROLL_SPAN] of the list. */
internal fun scrollPath(bounds: PixelRect, direction: ScrollDirection): GesturePath {
    val halfHeight = (bounds.height * SCROLL_SPAN / 2).toInt()
    val halfWidth = (bounds.width * SCROLL_SPAN / 2).toInt()
    val x = bounds.centerX
    val y = bounds.centerY
    return when (direction) {
        ScrollDirection.DOWN -> GesturePath.swipe(x, y + halfHeight, x, y - halfHeight, SCROLL_MILLIS)
        ScrollDirection.UP -> GesturePath.swipe(x, y - halfHeight, x, y + halfHeight, SCROLL_MILLIS)
        ScrollDirection.RIGHT -> GesturePath.swipe(x + halfWidth, y, x - halfWidth, y, SCROLL_MILLIS)
        ScrollDirection.LEFT -> GesturePath.swipe(x - halfWidth, y, x + halfWidth, y, SCROLL_MILLIS)
    }
}
