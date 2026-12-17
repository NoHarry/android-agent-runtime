package cc.noharry.agent.appserver.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.os.Build
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lean Android foreground turn controller keeping host-owned [Service]s promoted while turns are active
 * without injecting any `<service>` into bare host manifests (`BareManifestCheck`).
 */
@ExperimentalAppServerApi
class TurnForegroundController(
    private val context: Context,
    private val channelId: String = DEFAULT_CHANNEL_ID,
    private val channelName: String = "Agent Turns",
    private val notificationId: Int = DEFAULT_NOTIFICATION_ID,
    private val onActiveCountChanged: (activeTurns: Int, notification: Notification) -> Unit = { _, _ -> },
) : HostTurnLifecycleHook {
    private val activeTurns = AtomicInteger(0)

    override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {
        val count = activeTurns.incrementAndGet()
        onActiveCountChanged(count, buildNotification(count))
    }

    override suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, status: TurnStatus) {
        val count = activeTurns.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        onActiveCountChanged(count, buildNotification(count))
    }

    fun activeTurnCount(): Int = activeTurns.get()

    /** Promotes [service] to foreground using this controller's channel and current active-turn notification. */
    fun promoteService(service: Service, title: String? = null) {
        service.startForeground(notificationId, buildNotification(activeTurns.get().coerceAtLeast(1), title))
    }

    /** Demotes [service] out of foreground when zero turns remain active. */
    fun demoteIfIdle(service: Service): Boolean {
        if (activeTurns.get() > 0) return false
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        return true
    }

    fun buildNotification(activeCount: Int = activeTurns.get(), titleOverride: String? = null): Notification {
        val app = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = app.getSystemService(NotificationManager::class.java)
            mgr?.createNotificationChannel(NotificationChannel(channelId, channelName, NotificationManager.IMPORTANCE_LOW))
        }
        val title = titleOverride ?: if (activeCount <= 1) "Running agent turn" else "Running $activeCount agent turns"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(app, channelId) else @Suppress("DEPRECATION") Notification.Builder(app)
        return builder
            .setContentTitle(title)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(activeCount > 0)
            .build()
    }

    companion object {
        const val DEFAULT_CHANNEL_ID: String = "agent_app_server_turns"
        const val DEFAULT_NOTIFICATION_ID: Int = 1001
    }
}
