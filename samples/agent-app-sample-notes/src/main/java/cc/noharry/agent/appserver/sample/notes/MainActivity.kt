package cc.noharry.agent.appserver.sample.notes

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlin.coroutines.resume
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** The notes assistant's screen: talks to [AndroidAppServerHost], answers approvals, and connects custom models. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var client: AppClient
    private var sessionId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val baseUrl = field(R.string.base_url)
        val model = field(R.string.model)
        val apiKey = field(R.string.api_key).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val useModel = Button(this).apply { text = getString(R.string.use_model) }
        val transcript = TextView(this).apply { setTextIsSelectable(true) }
        val status = TextView(this).apply { text = getString(R.string.connecting) }
        val input = field(R.string.input_hint)
        val send = Button(this).apply { text = getString(R.string.send) }
        setContentView(buildLayout(transcript, listOf(status, input, send, baseUrl, model, apiKey, useModel)))

        // guide:start client
        client = AppClient(
            channel = AndroidAppServerHost.connect(this),
            scope = scope,
            onApprovalRequest = { req -> askPerson(req) },
        )
        scope.launch { connectAndListen(transcript, status) }
        send.setOnClickListener {
            val text = input.text.toString().trim()
            val sid = sessionId ?: return@setOnClickListener
            if (text.isEmpty()) return@setOnClickListener
            input.text.clear()
            status.text = getString(R.string.running)
            scope.launch { runCatching { client.startTurn(TurnStartParams(sid, text)) }.onFailure { status.text = it.message } }
        }
        // guide:end client
        useModel.setOnClickListener {
            val choice = ModelChoice(baseUrl.text.toString().trim(), model.text.toString().trim(), apiKey.text.toString().trim())
            scope.launch { runCatching { client.use(choice) }.onFailure { status.text = it.message } }
        }
    }

    private fun buildLayout(transcript: TextView, controls: List<android.view.View>) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(PADDING, PADDING, PADDING, PADDING)
        addView(ScrollView(context).apply { addView(transcript) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        controls.forEach { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }

    private suspend fun connectAndListen(transcript: TextView, status: TextView) {
        val init = client.initialize(InitializeParams("notes-screen", "1.0"))
        val sess = client.createSession(SessionCreateParams(title = "Notes"))
        sessionId = sess.sessionId
        client.subscribe(sess.sessionId, focus = true)
        status.text = init.serverName
        client.notificationsOf(ServerNotifications.TURN_COMPLETED).collect { done ->
            if (done.sessionId == sessionId) {
                transcript.text = formatTranscript(client.readSession(SessionReadParams(done.sessionId)).items)
                status.text = init.serverName
            }
        }
    }

    // guide:start approval
    /** Asks the user interactively for a pending tool approval request. */
    private suspend fun askPerson(request: ApprovalRequestParams): ApprovalRespondParams = suspendCancellableCoroutine { cont ->
        val dialog = AlertDialog.Builder(this)
            .setMessage(getString(R.string.approve_tool, request.tool.substringAfterLast("__")))
            .setPositiveButton(R.string.allow) { _, _ ->
                cont.resume(ApprovalRespondParams(request.sessionId, request.approvalId, ApprovalDecision.APPROVE_ONCE))
            }
            .setNegativeButton(R.string.deny) { _, _ ->
                cont.resume(ApprovalRespondParams(request.sessionId, request.approvalId, ApprovalDecision.DENY))
            }
            .setCancelable(false)
            .show()
        cont.invokeOnCancellation { dialog.dismiss() }
    }
    // guide:end approval

    override fun onDestroy() {
        client.close()
        scope.cancel()
        super.onDestroy()
    }

    private fun field(hint: Int) = EditText(this).apply { this.hint = getString(hint); setSingleLine() }

    private companion object {
        const val PADDING = 32
    }
}
