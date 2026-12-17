package cc.noharry.agent.androiduse

/**
 * Where an action lands, in logical [viewport] coordinates. A tap has `to` equal to `from`. Multi-point gestures
 * (`DRAW_PATH`, and optionally `SWIPE`/`TAP`) also carry their ordered waypoints in [path].
 */
data class AndroidUseGesturePreview(
    val kind: Kind,
    val viewport: AndroidUseViewport,
    val x: Int,
    val y: Int,
    val toX: Int = x,
    val toY: Int = y,
    val durationMs: Long = 0,
    val path: GesturePath? = null,
) {
    /** Display on which the gesture runs, taken from [viewport]. */
    val displayId: Int get() = viewport.displayId

    /** The kind of action being shown. */
    enum class Kind { TAP, LONG_PRESS, SWIPE, DRAW_PATH, TYPE }
}
