package cc.noharry.agent.androiduse.appserver

import cc.noharry.agent.androiduse.AndroidUseGesturePreview
import cc.noharry.agent.androiduse.AndroidUsePresenter
import cc.noharry.agent.appserver.protocol.DragParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.PointParams
import cc.noharry.agent.appserver.protocol.PresentationNotifications
import cc.noharry.agent.appserver.protocol.PresentationRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.server.Assistant

/**
 * Shows operating the screen on the [assistant] on screen, over the protocol: the card folds, the screen edges glow, and
 * the assistant points at each tap and drags along each swipe or drawn path. Logical preview coordinates are mapped to
 * physical display pixels via [AndroidUseGesturePreview.viewport] for the screen overlay protocol.
 */
internal class AppServerAndroidUsePresenter(private val assistant: Assistant) : AndroidUsePresenter {
    override suspend fun onRunStarted(runId: String) = show(PresentationRequests.ANDROID_USE_BEGIN, Empty)

    override suspend fun beforeCapture() = show(PresentationRequests.ANDROID_USE_HIDE, Empty)

    override suspend fun afterCapture() = assistant.tell(PresentationNotifications.ANDROID_USE_REVEAL, Empty)

    override suspend fun beforeGesture(preview: AndroidUseGesturePreview) {
        // The overlay covers the main display only.
        if (preview.displayId != MAIN_DISPLAY_ID) return
        val (fromX, fromY) = preview.viewport.toPhysical(preview.x, preview.y)
        when (preview.kind) {
            AndroidUseGesturePreview.Kind.SWIPE, AndroidUseGesturePreview.Kind.DRAW_PATH -> {
                val (toX, toY) = preview.viewport.toPhysical(preview.toX, preview.toY)
                show(PresentationRequests.ANDROID_USE_DRAG, DragParams(fromX, fromY, toX, toY, preview.durationMs))
            }
            AndroidUseGesturePreview.Kind.TAP, AndroidUseGesturePreview.Kind.LONG_PRESS ->
                show(PresentationRequests.ANDROID_USE_POINT, PointParams(fromX, fromY, press = true))
            AndroidUseGesturePreview.Kind.TYPE ->
                show(PresentationRequests.ANDROID_USE_POINT, PointParams(fromX, fromY, press = false))
        }
    }

    /** Returns once shown, or at once when no assistant is up. */
    private suspend fun <P> show(method: RequestMethod<P, Empty>, params: P) {
        if (assistant.ready) assistant.ask(method, params)
    }
}

private const val MAIN_DISPLAY_ID = 0
