package cc.noharry.agent.appserver.sample.habits

// guide:start agent
import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tally's single protocol client for the service and tests: serializes turns, answers tool approvals in code
 * (allowing `log_habit` always and `reset_habit` only when `allowReset = true`), starts fresh sessions,
 * and toggles [HabitListPlugin] on the active [AndroidAppServerHost].
 */
object HabitsAgent {
    const val TAG = "HabitsAgent"

    val scope = MainScope()
    private val requests = Mutex()
    private var client: AppClient? = null
    private var sessionId: String? = null
    private var resetAllowed = false

    /** Runs one turn for [text] and returns its final response. Resets are allowed only when [allowReset] is true. */
    suspend fun ask(context: Context, text: String, allowReset: Boolean = false): String = requests.withLock {
        val (activeClient, sid) = ensureSession(context)
        resetAllowed = allowReset
        val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
            activeClient.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
        }
        activeClient.startTurn(TurnStartParams(sid, text))
        val done = withTimeoutOrNull(TURN_MS) { ended.await() }
        if (done == null) {
            ended.cancel()
            return@withLock "no answer within ${TURN_MS / 1000} s"
        }
        done.finalResponse.ifBlank { "no answer" }
    }

    /** Creates and subscribes to a fresh canonical session via `session/create`. */
    suspend fun newConversation(context: Context) {
        requests.withLock {
            val activeClient = ensureClient(context)
            val created = activeClient.createSession(SessionCreateParams(title = "Habits"))
            activeClient.subscribe(created.sessionId, focus = true)
            sessionId = created.sessionId
        }
    }

    /** Installs or uninstalls [HabitListPlugin] dynamically while the server runs. */
    suspend fun setPlugin(context: Context, id: String, on: Boolean) {
        requests.withLock {
            val host = AndroidAppServerHost.activeOrNull() ?: installHabitsHost(context)
            host.start()
            if (on) {
                if (id == HabitListPlugin.PLUGIN_ID) host.server.installPlugin(HabitListPlugin(context.applicationContext ?: context))
            } else {
                host.server.uninstallPlugin(id)
            }
        }
    }

    internal fun resetForTests() {
        client?.close()
        client = null
        sessionId = null
        resetAllowed = false
    }

    private suspend fun ensureClient(context: Context): AppClient = client ?: AppClient(
        channel = AndroidAppServerHost.connect(context.applicationContext ?: context),
        scope = scope,
        onApprovalRequest = { request -> decide(request) },
    ).also {
        it.initialize(InitializeParams("habits", "1.0"))
        client = it
    }

    private suspend fun ensureSession(context: Context): Pair<AppClient, String> {
        val activeClient = ensureClient(context)
        val sid = sessionId ?: activeClient.createSession(SessionCreateParams(title = "Habits")).sessionId.also {
            activeClient.subscribe(it, focus = true)
            sessionId = it
        }
        return activeClient to sid
    }

    private fun decide(request: ApprovalRequestParams): ApprovalRespondParams {
        val allowed = when (request.tool) {
            LOG_TOOL -> true
            RESET_TOOL -> resetAllowed
            else -> false
        }
        Log.i(TAG, "approval: ${request.tool} ${if (allowed) "allowed" else "refused"}")
        val decision = if (allowed) ApprovalDecision.APPROVE_ONCE else ApprovalDecision.DENY
        return ApprovalRespondParams(request.sessionId, request.approvalId, decision)
    }

    private const val TURN_MS = 50_000L
}
// guide:end agent
