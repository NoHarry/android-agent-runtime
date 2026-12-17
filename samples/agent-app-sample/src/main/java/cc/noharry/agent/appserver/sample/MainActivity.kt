package cc.noharry.agent.appserver.sample

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Minimal protocol-only screen connected to [AndroidAppServerHost] via canonical [AppClient]. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var client: AppClient
    private lateinit var transcript: TextView
    private lateinit var status: TextView
    private var sessionId: String? = null
    private val lines = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val input = EditText(this).apply { hint = getString(R.string.input_hint) }
        val send = Button(this).apply { text = getString(R.string.send) }
        status = TextView(this).apply { text = getString(R.string.connecting) }
        transcript = TextView(this).apply { setTextIsSelectable(true) }
        setContentView(buildLayout(input, send))

        client = AppClient(AndroidAppServerHost.connect(this), scope = scope)
        scope.launch { connectAndStream() }
        send.setOnClickListener { submitInput(input) }
    }

    private fun buildLayout(input: EditText, send: Button) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(PADDING, PADDING, PADDING, PADDING)
        addView(ScrollView(context).apply { addView(transcript) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(status)
        addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(send)
    }

    private suspend fun connectAndStream() {
        val init = client.initialize(InitializeParams(clientName = "agent-app-sample", clientVersion = "1.0"))
        val session = client.createSession(SessionCreateParams(title = "Sample"))
        sessionId = session.sessionId
        client.subscribe(session.sessionId, focus = true)
        status.text = init.serverName
        scope.launch {
            client.notificationsOf(ServerNotifications.TURN_COMPLETED).collect { done ->
                if (done.sessionId == sessionId) {
                    if (done.finalResponse.isNotBlank()) appendLine(done.finalResponse)
                    status.text = init.serverName
                }
            }
        }
    }

    private fun submitInput(input: EditText) {
        val text = input.text.toString().trim()
        val sid = sessionId ?: return
        if (text.isEmpty()) return
        input.text.clear()
        appendLine("> $text")
        status.text = getString(R.string.running)
        scope.launch {
            runCatching { client.startTurn(TurnStartParams(sid, text)) }
                .onFailure { status.text = it.message ?: "error" }
        }
    }

    private fun appendLine(line: String) {
        lines += line
        transcript.text = lines.joinToString("\n\n")
    }

    override fun onDestroy() {
        client.close()
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val PADDING = 32
    }
}
