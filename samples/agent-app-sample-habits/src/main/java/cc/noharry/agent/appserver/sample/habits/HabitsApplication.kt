package cc.noharry.agent.appserver.sample.habits

import android.app.Application
import android.content.Context
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.model.WireModelClientFactory

private const val HABITS_INSTRUCTIONS =
    "You are Tally, a habit tracker assistant on the user's device. You log habits, report streaks and answer in one short sentence. " +
        "Never tell the user a streak from memory: read it with the streak tool every time."

/** Installs Tally, a headless offline habit tracker host with [HabitsTools], [HabitListPlugin], and [HabitsScript]. */
fun installHabitsHost(context: Context): AndroidAppServerHost = AndroidAppServerHost.install(
    context = context,
    clientFactory = WireModelClientFactory { HabitsScript },
    serverName = "agent-app-sample-habits",
    profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
    toolProviders = listOf(HabitsTools(context)),
    plugins = listOf(HabitListPlugin(context)),
    discoverManifestPlugins = false,
    configure = { base ->
        AppServerConfig(
            store = base.store,
            clientFactory = base.clientFactory,
            serverName = base.serverName,
            profilePolicy = base.profilePolicy,
            systemInstructions = HABITS_INSTRUCTIONS,
            toolProviders = base.toolProviders,
            plugins = base.plugins,
        )
    },
)

/** Starts the canonical app server as Tally when the process starts. */
class HabitsApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        installHabitsHost(this)
    }
}
