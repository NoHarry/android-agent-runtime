package cc.noharry.agent.androiduse.appserver

import cc.noharry.agent.androiduse.AndroidUseGesturePreview
import cc.noharry.agent.androiduse.AndroidUseViewport
import cc.noharry.agent.androiduse.GesturePath
import cc.noharry.agent.androiduse.GesturePoint
import cc.noharry.agent.appserver.protocol.DragParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.OverlayCommand
import cc.noharry.agent.appserver.protocol.PointParams
import cc.noharry.agent.appserver.protocol.PresentationRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.server.Assistant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AppServerAndroidUsePresenterTest {
    @Test
    fun presenterMapsLogicalViewportCoordinatesToPhysicalScreenPixels() = runTest {
        val requests = mutableListOf<Pair<String, Any?>>()
        val assistant = RecordingAssistant(requests)
        val presenter = AppServerAndroidUsePresenter(assistant)
        val viewport = AndroidUseViewport(
            logicalWidth = 500,
            logicalHeight = 1000,
            physicalWidth = 1000,
            physicalHeight = 2000,
            rotation = 0,
            displayId = 0,
        )

        presenter.beforeGesture(AndroidUseGesturePreview(AndroidUseGesturePreview.Kind.TAP, viewport, 100, 250))
        presenter.beforeGesture(
            AndroidUseGesturePreview(
                kind = AndroidUseGesturePreview.Kind.DRAW_PATH,
                viewport = viewport,
                x = 50,
                y = 100,
                toX = 400,
                toY = 800,
                durationMs = 600L,
                path = GesturePath(listOf(GesturePoint(50, 100), GesturePoint(200, 400), GesturePoint(400, 800)), 600L),
            ),
        )
        presenter.beforeGesture(AndroidUseGesturePreview(AndroidUseGesturePreview.Kind.TAP, viewport.copy(displayId = 1), 10, 10))

        assertEquals(
            listOf(
                PresentationRequests.ANDROID_USE_POINT.name to PointParams(200, 500, press = true),
                PresentationRequests.ANDROID_USE_DRAG.name to DragParams(100, 200, 800, 1600, 600L),
            ),
            requests,
        )
    }

    private class RecordingAssistant(private val requests: MutableList<Pair<String, Any?>>) : Assistant {
        override val ready: Boolean = true
        override val inFront: Boolean = false
        override fun ensureRunning(done: (String?) -> Unit) = done(null)
        override fun start(open: Boolean, done: (String?) -> Unit) = done(null)
        override suspend fun card(command: OverlayCommand): String? = null
        override fun wake(origin: String, taken: (Boolean) -> Unit) = taken(false)

        @Suppress("UNCHECKED_CAST")
        override suspend fun <P, R> ask(method: RequestMethod<P, R>, params: P): R? {
            requests += method.name to params
            return Empty as R
        }

        override fun <P> tell(method: NotificationMethod<P>, params: P) = Unit
    }
}
