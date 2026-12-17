package cc.noharry.agent.appserver.sample.notes

// guide:start first-agent
import android.app.Application
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy

/** Starts the canonical app server as a notes assistant when the process starts, before any screen or service. */
class NotesApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidAppServerHost.install(
            context = this,
            serverName = "agent-app-sample-notes",
            profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
            toolProviders = listOf(NotesTools(this)),
            plugins = listOf(NoteStatsPlugin(this)),
            configure = { base -> applyBuiltModel(base) },
        )
    }
}

private fun applyBuiltModel(base: AppServerConfig): AppServerConfig = AppServerConfig(
    store = base.store,
    clientFactory = base.clientFactory,
    serverName = base.serverName,
    profilePolicy = base.profilePolicy,
    initialProviderId = if (BuildConfig.MODEL_BASE_URL.isNotBlank()) "notes-built" else base.initialProviderId,
    initialBaseUrl = BuildConfig.MODEL_BASE_URL.ifBlank { base.initialBaseUrl },
    initialModel = BuildConfig.MODEL_NAME.ifBlank { base.initialModel },
    initialApiKey = BuildConfig.MODEL_KEY.ifBlank { base.initialApiKey },
    officialEndpoints = base.officialEndpoints,
    systemInstructions = NOTES_INSTRUCTIONS,
    toolProviders = base.toolProviders,
    completionHooks = listOf(AskBeforeSavingSecrets),
    plugins = base.plugins,
)

private const val NOTES_INSTRUCTIONS =
    "You are Notes, an assistant that keeps the user's notes on this device. " +
        "Save notes with add_note, read notes before answering, and never invent notes."
// guide:end first-agent
