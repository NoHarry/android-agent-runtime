package cc.noharry.agent.appserver.sample.notes

// guide:start plugin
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
import java.io.File
import org.json.JSONObject

/** Canonical [AppServerPlugin] counting note words and contributing a rule block. */
class NoteStatsPlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = "note-stats"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(NoteStats(context))
        registrar.addContextContributor(
            ContextContributor {
                ContextContribution("note-stats", listOf("When asked how much is noted, count words with count_words."))
            },
        )
        registrar.addFeatureFlag("note-stats")
    }
}

private class NoteStats(context: Context) : ToolProvider {
    private val file = File(context.filesDir, "notes.txt")

    override val providerId: String = "note_stats"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor("count_words", "Count the words in all saved notes.", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val words = if (file.exists()) file.readText().split(Regex("""\s+""")).count { it.isNotBlank() } else 0
        return ToolCallResult(success = true, resultJson = JSONObject().put("words", words).toString())
    }
}
// guide:end plugin
