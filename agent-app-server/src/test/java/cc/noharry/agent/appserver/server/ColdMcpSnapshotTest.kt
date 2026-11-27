@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.mcp.MCP_PREFS_NAME
import cc.noharry.agent.appserver.model.ScriptedModel
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.McpSection
import cc.noharry.agent.appserver.protocol.ServerSnapshot
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ColdMcpSnapshotTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mounted = ConcurrentHashMap.newKeySet<String>()
    private val called = CompletableDeferred<Pair<String, String>>()
    private lateinit var client: ServerClient

    @Before fun reset() = AppServerTesting.reset()

    @After fun stop() {
        if (::client.isInitialized) onMain {
            RuntimeSession.stopAllRuns().join()
            client.close()
        }
        scope.cancel()
        AppServerTesting.reset()
    }

    @Test fun firstSnapshotShowsPluginToolsAfterAStartupWatcherReadTheOldList() = onMain {
        val snapshot = start()
        val providers = snapshot.sections.filterIsInstance<McpSection>().single().mcpProviders
        val expected = listOf("tools_json" to false, "fixture_default" to true, "fixture_saved" to true, "fixture_off" to false)
        assertEquals(expected, providers.map { it.id to it.enabled })
        assertEquals(expected, client.state.value.mcpProviders.map { it.id to it.enabled })
    }

    @Test fun aTurnMountsPluginToolsAfterAStartupWatcherReadTheOldList() = onMain {
        start()
        client.request(ClientRequests.TURN_START, TurnStartParams("Use the fixture tool."))
        assertEquals("fixture_saved" to "ping", withTimeout(15_000) { called.await() })
        assertEquals(setOf("fixture_default", "fixture_saved"), mounted)
    }

    private suspend fun start(): ServerSnapshot {
        app.getSharedPreferences(MCP_PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("mcp_provider_fixture_saved", true)
            .putBoolean("mcp_provider_fixture_off", false)
            .commit()
        val primed = CompletableDeferred<List<String>>()
        val startupWatcher = object : AppServerPlugin {
            override val id = "startup-watcher"
            override fun apply(ctx: PluginContext) {
                val detach = ctx.turns.watch { state -> primed.complete(state.mcpProviders.map { it.id }) }
                ctx.onStop(detach)
            }
        }
        val tools = object : AppServerPlugin {
            override val id = "fixture-tools"
            override fun apply(ctx: PluginContext) {
                ctx.toolServers(listOf(server("fixture_default", true), server("fixture_saved", false), server("fixture_off", true)))
            }
        }
        AppServer.install(app, AppServerConfig(
            name = "cold-tools", plugins = listOf(startupWatcher, tools), approvals = ConfirmationMode.ALLOW_ALL_SESSION,
            simulatedBackend = true, simulatedModel = { model },
        ))
        assertEquals("the watcher reads the list before tool registration is published", listOf("tools_json"), primed.await())
        client = ServerClient(AppServer.connect(app), ClientInfo("cold-tools"), scope = scope)
        return client.connect().snapshot
    }

    private fun server(id: String, enabled: Boolean) = PluginToolServer(id, id, { id }, onAtFirst = enabled) { _, wrap ->
        mounted += id
        wrap(object : ToolProvider {
            override val providerId = id
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() =
                listOf(ToolDescriptor("ping", inputSchemaJson = """{"type":"object"}""", effectKind = "READ_ONLY"))

            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                called.complete(providerId to toolName)
                return ToolCallResult(success = true, resultJson = """{"ok":true}""")
            }
        })
    }

    private val model = ScriptedModel {
        otherwise {
            call("fixture_saved", "ping")
            answer("Done.")
        }
    }

    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        while (!running.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(5)
        }
        return runBlocking { withTimeout(1_000) { running.await() } }
    }
}
