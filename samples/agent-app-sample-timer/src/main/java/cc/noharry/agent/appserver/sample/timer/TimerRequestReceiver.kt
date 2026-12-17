package cc.noharry.agent.appserver.sample.timer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// guide:start receiver
/**
 * The app's only way in:
 * `adb shell am broadcast --include-stopped-packages -n cc.noharry.agent.appserver.sample.timer/.TimerRequestReceiver -e text "…"`
 * Runs one turn per broadcast intent over canonical [AppClient] and logs the answer under tag `TimerAgent`.
 */
class TimerRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text")?.trim().orEmpty()
        if (text.isEmpty()) {
            Log.w(TAG, "no 'text' extra; nothing to do")
            return
        }
        val pending = goAsync()
        TimerAgent.scope.launch {
            try {
                Log.i(TAG, "answer: ${TimerAgent.ask(context.applicationContext, text)}")
            } finally {
                pending.finish()
            }
        }
    }
}
// guide:end receiver

private const val TAG = "TimerAgent"

/** Process-wide protocol client running turns sequentially and toggling dynamic plugins between turns. */
object TimerAgent {
    internal val scope = MainScope()
    private val turns = Mutex()
    private var client: AppClient? = null
    private var sessionId: String? = null

    /** Runs one turn for [text] and returns its final response, or a timeout notice. */
    suspend fun ask(app: Context, text: String): String = turns.withLock {
        val (activeClient, sid) = ensureSession(app)
        val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
            activeClient.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
        }
        activeClient.startTurn(TurnStartParams(sid, text))
        val done = withTimeoutOrNull(TURN_TIMEOUT_MS) { ended.await() }
        if (done == null) {
            ended.cancel()
            return@withLock "no answer within ${TURN_TIMEOUT_MS / 1000} s"
        }
        done.finalResponse.ifBlank { "no answer" }
    }

    // guide:start install
    /** Dynamically installs [KitchenMeasuresPlugin] onto the active [AndroidAppServerHost]. */
    suspend fun installMeasures(app: Context): String = turns.withLock {
        val host = AndroidAppServerHost.activeOrNull() ?: installTimerHost(app)
        host.start()
        val ok = host.server.installPlugin(KitchenMeasuresPlugin)
        if (ok) "installed ${KitchenMeasuresPlugin.pluginId}" else "not installed"
    }

    /** Dynamically uninstalls [KitchenMeasuresPlugin] from the active [AndroidAppServerHost]. */
    suspend fun removeMeasures(): Boolean = turns.withLock {
        AndroidAppServerHost.activeOrNull()?.server?.uninstallPlugin(KitchenMeasuresPlugin.pluginId) ?: false
    }
    // guide:end install

    internal fun resetForTests() {
        client?.close()
        client = null
        sessionId = null
    }

    private suspend fun ensureSession(app: Context): Pair<AppClient, String> {
        val activeClient = client ?: AppClient(AndroidAppServerHost.connect(app), scope = scope).also {
            it.initialize(InitializeParams("agent-app-sample-timer", "1.0"))
            client = it
        }
        val sid = sessionId ?: activeClient.createSession(SessionCreateParams(title = "Kitchen timers")).sessionId.also {
            activeClient.subscribe(it, focus = true)
            sessionId = it
        }
        return activeClient to sid
    }

    private const val TURN_TIMEOUT_MS = 50_000L
}
