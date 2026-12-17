package cc.noharry.agent.appserver.sample.notes

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.android.TurnForegroundController
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

// guide:start service
/** Headless foreground service running one notes turn per start intent over canonical [AppClient]. */
class AgentService : Service() {
    private val scope = MainScope()
    private var client: AppClient? = null
    private var sessionId: String? = null
    private val foreground by lazy { TurnForegroundController(this, CHANNEL, getString(R.string.service_channel), NOTIFICATION) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        foreground.promoteService(this, getString(R.string.service_working))
        val prompt = intent?.getStringExtra("prompt")?.trim().orEmpty()
        scope.launch {
            val answer = runCatching { answer(prompt) }.getOrElse { "failed: ${it.message}" }
            Log.i(TAG, "answer: $answer")
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun answer(prompt: String): String {
        if (prompt.isEmpty()) return "no prompt"
        val activeClient = client ?: AppClient(AndroidAppServerHost.connect(this), scope = scope).also {
            it.initialize(InitializeParams("notes-service", "1.0", ceiling = ConnectionCeilingDto(interactive = false)))
            client = it
        }
        val sid = sessionId ?: activeClient.createSession(SessionCreateParams(title = "Notes service")).sessionId.also {
            activeClient.subscribe(it)
            sessionId = it
        }
        val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
            activeClient.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
        }
        activeClient.startTurn(TurnStartParams(sid, prompt))
        return ended.await().finalResponse.ifBlank { "no answer" }
    }

    override fun onDestroy() {
        client?.close()
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "NotesAgent"
        const val CHANNEL = "requests"
        const val NOTIFICATION = 1
    }
}
// guide:end service
