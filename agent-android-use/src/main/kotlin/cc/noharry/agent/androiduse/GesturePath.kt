package cc.noharry.agent.androiduse

/** One `(x, y)` waypoint in a [GesturePath]. */
data class GesturePoint(val x: Int, val y: Int)

/**
 * A single continuous touch gesture: 1 point for a tap/long press, 2 points for a swipe, or 2..N ordered waypoints for
 * `draw_path`, dispatched over [durationMs].
 */
data class GesturePath(
    val points: List<GesturePoint>,
    val durationMs: Long,
) {
    init {
        require(points.isNotEmpty()) { "GesturePath needs at least one point." }
        require(durationMs > 0) { "GesturePath durationMs must be positive." }
    }

    val start: GesturePoint get() = points.first()
    val end: GesturePoint get() = points.last()

    companion object {
        fun tap(x: Int, y: Int, durationMs: Long): GesturePath =
            GesturePath(listOf(GesturePoint(x, y)), durationMs)

        fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long): GesturePath =
            GesturePath(listOf(GesturePoint(fromX, fromY), GesturePoint(toX, toY)), durationMs)
    }
}
