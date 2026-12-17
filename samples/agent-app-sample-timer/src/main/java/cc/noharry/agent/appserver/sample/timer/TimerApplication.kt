package cc.noharry.agent.appserver.sample.timer

import android.app.Application
import android.content.Context
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlin.math.roundToLong
import org.json.JSONObject

/** The 4-hour rule as the system prompt carries it; [TimerTools] enforces it either way. */
const val MAX_TIMER_RULE =
    "Never start a timer longer than 4 hours (14400 seconds). If the user asks for a longer one, do not call start_timer; " +
        "ask them to confirm a shorter duration instead."

private const val TIMER_INSTRUCTIONS =
    "You are Pip, a kitchen timer assistant running on the user's device. " +
        "You start, list and cancel cooking timers through your tools and answer in one short sentence. $MAX_TIMER_RULE"

// guide:start config
/** Installs Pip, a headless offline kitchen timer host backed by `.flog` storage and [TimerScript]. */
fun installTimerHost(context: Context): AndroidAppServerHost = AndroidAppServerHost.install(
    context = context,
    clientFactory = WireModelClientFactory { TimerScript },
    serverName = "agent-app-sample-timer",
    profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
    toolProviders = listOf(TimerTools()),
    discoverManifestPlugins = false,
    configure = { base ->
        AppServerConfig(
            store = base.store,
            clientFactory = base.clientFactory,
            serverName = base.serverName,
            profilePolicy = base.profilePolicy,
            systemInstructions = TIMER_INSTRUCTIONS,
            toolProviders = base.toolProviders,
            plugins = base.plugins,
        )
    },
)

class TimerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        installTimerHost(this)
    }
}
// guide:end config

/** Dynamically installable canonical [AppServerPlugin] providing kitchen cup-to-ml conversion. */
object KitchenMeasuresPlugin : AppServerPlugin {
    override val pluginId: String = "com.example.kitchen.measures"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(KitchenMeasuresTools)
        registrar.addFeatureFlag("kitchen-measures")
    }
}

private object KitchenMeasuresTools : ToolProvider {
    override val providerId: String = "measures"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "cups_to_ml",
            description = "Converts US cups to milliliters.",
            inputSchemaJson = """{"type":"object","properties":{"cups":{"type":"number"}},"required":["cups"]}""",
            effectKind = "READ_ONLY",
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val cups = runCatching { JSONObject(argumentsJson).optDouble("cups", Double.NaN) }.getOrDefault(Double.NaN)
        if (cups.isNaN() || cups < 0.0) {
            return ToolCallResult(false, JSONObject().put("error", "non-negative cups required").toString())
        }
        return ToolCallResult(true, JSONObject().put("ml", (cups * 236.588).roundToLong()).toString())
    }
}
