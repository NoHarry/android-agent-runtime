package cc.noharry.agent.androiduse

import kotlin.math.roundToInt

/**
 * Single canonical coordinate frame for an Android Use observation, action, screenshot, protected zone, and gesture
 * preview.
 *
 * All model-facing coordinates (elements, static content, blocked areas, gesture targets, and gesture previews) use
 * the normalized logical viewport `[0, logicalWidth) x [0, logicalHeight)` regardless of whether a screenshot is
 * attached, and map to physical display pixels via independent X/Y scale factors.
 */
data class AndroidUseViewport(
    val logicalWidth: Int,
    val logicalHeight: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val rotation: Int,
    val displayId: Int,
) {
    init {
        require(logicalWidth > 0 && logicalHeight > 0) { "Logical viewport dimensions must be positive." }
        require(physicalWidth > 0 && physicalHeight > 0) { "Physical display dimensions must be positive." }
        require(displayId >= 0) { "displayId must not be negative." }
    }

    /** Horizontal ratio from physical display pixels to logical viewport coordinates. */
    val scaleX: Double get() = logicalWidth.toDouble() / physicalWidth.toDouble()

    /** Vertical ratio from physical display pixels to logical viewport coordinates. */
    val scaleY: Double get() = logicalHeight.toDouble() / physicalHeight.toDouble()

    /** True when `(x, y)` lies within the logical viewport bounds. */
    fun containsLogical(x: Int, y: Int): Boolean = x in 0 until logicalWidth && y in 0 until logicalHeight

    /** Maps a logical viewport point to physical display pixels, clamped to the physical display. */
    fun toPhysical(x: Int, y: Int): Pair<Int, Int> {
        val px = (x.toDouble() * physicalWidth / logicalWidth).roundToInt().coerceIn(0, physicalWidth - 1)
        val py = (y.toDouble() * physicalHeight / logicalHeight).roundToInt().coerceIn(0, physicalHeight - 1)
        return px to py
    }

    /** Maps a physical display point to logical viewport coordinates, clamped to the logical viewport. */
    fun toLogical(x: Int, y: Int): Pair<Int, Int> {
        val lx = (x.toDouble() * logicalWidth / physicalWidth).roundToInt().coerceIn(0, logicalWidth - 1)
        val ly = (y.toDouble() * logicalHeight / physicalHeight).roundToInt().coerceIn(0, logicalHeight - 1)
        return lx to ly
    }

    companion object {
        /** Builds the canonical logical viewport for a display within [maxLogicalPixels], never enlarging it. */
        fun forDisplay(
            physicalWidth: Int,
            physicalHeight: Int,
            rotation: Int = 0,
            displayId: Int = DEFAULT_DISPLAY_ID,
            maxLogicalPixels: Int = DEFAULT_MAX_SCREENSHOT_PIXELS,
        ): AndroidUseViewport {
            val safeWidth = physicalWidth.coerceAtLeast(1)
            val safeHeight = physicalHeight.coerceAtLeast(1)
            val scale = screenshotScale(safeWidth, safeHeight, maxLogicalPixels)
            val logicalWidth = (safeWidth * scale).roundToInt().coerceAtLeast(1)
            val logicalHeight = (safeHeight * scale).roundToInt().coerceAtLeast(1)
            return AndroidUseViewport(
                logicalWidth = logicalWidth,
                logicalHeight = logicalHeight,
                physicalWidth = safeWidth,
                physicalHeight = safeHeight,
                rotation = rotation,
                displayId = displayId.coerceAtLeast(0),
            )
        }
    }
}

/** Projects a physical rectangle into logical viewport coordinates using independent X/Y scaling. */
internal fun AndroidUseViewport.toLogicalRect(rect: PixelRect): PixelRect {
    val left = (rect.left * scaleX).roundToInt().coerceIn(0, logicalWidth)
    val top = (rect.top * scaleY).roundToInt().coerceIn(0, logicalHeight)
    val right = (rect.right * scaleX).roundToInt().coerceIn(left, logicalWidth)
    val bottom = (rect.bottom * scaleY).roundToInt().coerceIn(top, logicalHeight)
    return PixelRect(left, top, right, bottom)
}

/** Maps a logical [GesturePath] into physical display pixels for gesture dispatch. */
internal fun AndroidUseViewport.toPhysicalPath(path: GesturePath): GesturePath =
    GesturePath(
        points = path.points.map { point ->
            val (px, py) = toPhysical(point.x, point.y)
            GesturePoint(px, py)
        },
        durationMs = path.durationMs,
    )

/**
 * True when the closed line segment from `(x1, y1)` to `(x2, y2)` enters or crosses [rect].
 * Uses Liang-Barsky clipping so swipes and multi-point paths cannot jump across a protected system bar.
 */
internal fun segmentIntersectsRect(x1: Int, y1: Int, x2: Int, y2: Int, rect: PixelRect): Boolean {
    if (rect.isEmpty()) return false
    if (rect.contains(x1, y1) || rect.contains(x2, y2)) return true
    val dx = (x2 - x1).toDouble()
    val dy = (y2 - y1).toDouble()
    val minX = rect.left.toDouble()
    val maxX = (rect.right - 1).toDouble()
    val minY = rect.top.toDouble()
    val maxY = (rect.bottom - 1).toDouble()
    var t0 = 0.0
    var t1 = 1.0
    val clips = arrayOf(
        -dx to (x1 - minX),
        dx to (maxX - x1),
        -dy to (y1 - minY),
        dy to (maxY - y1),
    )
    for ((p, q) in clips) {
        if (p == 0.0) {
            if (q < 0.0) return false
        } else {
            val r = q / p
            if (p < 0.0) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
        }
    }
    return t0 <= t1
}
