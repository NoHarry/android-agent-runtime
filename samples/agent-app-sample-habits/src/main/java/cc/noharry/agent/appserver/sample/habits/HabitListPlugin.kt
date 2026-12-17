package cc.noharry.agent.appserver.sample.habits

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import org.json.JSONArray
import org.json.JSONObject

// guide:start plugin
/**
 * Listing every habit, as a canonical [AppServerPlugin] that can be installed or uninstalled while the host runs.
 * Provides the `list_habits` tool and contributes a live tracked-habit count to each turn's context.
 */
class HabitListPlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(HabitList(context))
        registrar.addContextContributor(
            ContextContributor {
                val count = HabitStore(context).names().size
                ContextContribution(
                    namespace = PLUGIN_ID,
                    systemBlocks = listOf(
                        "When asked which habits are tracked, list them with list_habits.",
                        "Habits tracked: $count.",
                    ),
                )
            },
        )
        registrar.addFeatureFlag(PLUGIN_ID)
    }

    companion object {
        const val PLUGIN_ID: String = "habit-list"
    }
}
// guide:end plugin

private class HabitList(context: Context) : ToolProvider {
    private val store = HabitStore(context)

    override val providerId: String = "habit_list"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor("list_habits", "List every habit the user tracks.", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        ToolCallResult(success = true, resultJson = JSONObject().put("habits", JSONArray(store.names())).toString())
}
