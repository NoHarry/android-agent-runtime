package cc.noharry.agent.appserver.mcp
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.PluginAdditions
import cc.noharry.agent.appserver.server.PluginToolServer
import cc.noharry.agent.appserver.server.RuntimeBackend
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Configured MCP servers: standard servers by address, token and headers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh")
class McpServerConfigTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun noServerComesConfiguredAndTheFixedProvidersSurroundTheConfiguredOnes() {
        assertTrue(loadMcpServers(context).isEmpty())
        // A host that lists no plugin has only the bundled tools; a plugin's tool servers follow the configured ones.
        assertEquals(listOf(DEBUG_MCP_PROVIDER_TOOLS_JSON), loadMcpProviders(context).map { it.id })
        AppHost.install(additions = PluginAdditions(toolServers = listOf(toolServer("dev_calendar"), toolServer("dev_media"))))
        try {
            assertFixedProvidersSurround()
        } finally {
            AppHost.install(additions = PluginAdditions.NONE)
        }
    }

    private fun assertFixedProvidersSurround() {
        val id = (saveMcpServerDraft(context, McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp")) as McpSaveResult.Saved).id
        assertEquals(listOf(DEBUG_MCP_PROVIDER_TOOLS_JSON, id, "dev_calendar", "dev_media"), loadMcpProviders(context).map { it.id })
        assertTrue(loadMcpProviders(context).single { it.id == id }.enabled)
        // No configured server takes a plugin's id.
        val draft = McpServerDraft(null, "Calendar", McpServerKind.HTTP, url = "https://calendar.test/mcp", preferredId = "dev_media")
        assertFalse((saveMcpServerDraft(context, draft) as McpSaveResult.Saved).id == "dev_media")
    }

    private fun toolServer(id: String) = PluginToolServer(id, id, { id }) { _, wrap -> wrap(ToolsJsonMcpProvider.fromAssets(context)) }

    @Test
    fun badFieldsAreRefusedWithAReason() {
        fun reason(draft: McpServerDraft) = (saveMcpServerDraft(context, draft) as McpSaveResult.Rejected).reason

        assertTrue(reason(McpServerDraft(null, " ", McpServerKind.HTTP, url = "https://a.test/mcp")).contains("名称"))
        assertTrue(reason(McpServerDraft(null, "x", McpServerKind.HTTP, url = "ftp://a.test")).contains("https://"))
        assertTrue(reason(McpServerDraft(null, "x", McpServerKind.HTTP, url = "http://a.test/mcp")).contains("只能连本机"))
        assertTrue(reason(McpServerDraft(null, "x", McpServerKind.HTTP, url = "https://a.test", headers = "no colon")).contains("名称: 值"))
        assertTrue(reason(McpServerDraft(null, "x", McpServerKind.HTTP, url = "https://a.test", headers = "Accept: x")).contains("Accept"))
        assertEquals(0, loadMcpServers(context).size)
    }

    @Test
    fun aStandardServerKeepsItsTokenAndHeadersOffSettingsAndAcrossEdits() {
        val id = (saveMcpServerDraft(
            context,
            McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp", token = "secret-1", headers = "X-Api-Key: k1\nX-Team: car"),
        ) as McpSaveResult.Saved).id

        assertEquals(
            mapOf("X-Api-Key" to "k1", "X-Team" to "car", "Authorization" to "Bearer secret-1"),
            McpSecrets.requestHeaders(context, id),
        )
        val prefs = context.getSharedPreferences("app_server_mcp_servers", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse("the token never lands in settings", prefs.contains("secret-1") || prefs.contains("k1"))

        saveMcpServerDraft(context, McpServerDraft(id, "Weather 2", McpServerKind.HTTP, url = "https://weather.test/v2"))
        assertEquals("Bearer secret-1", McpSecrets.requestHeaders(context, id)["Authorization"])
        assertEquals("https://weather.test/v2", loadMcpServers(context).single { it.id == id }.url)

        saveMcpServerDraft(context, McpServerDraft(id, "Weather 2", McpServerKind.HTTP, url = "https://weather.test/v2", clearSecrets = true))
        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())
    }

    @Test
    fun idsAreShortAsciiAndUniqueAndServersCanBeDeleted() {
        val weather = (saveMcpServerDraft(context, McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp")) as McpSaveResult.Saved).id
        val servers = loadMcpServers(context)
        assertEquals("weather", weather)
        assertEquals("mcp", newMcpServerId("天气", servers))
        assertEquals("weather2", newMcpServerId("Weather", servers))
        assertEquals("toolsjson", newMcpServerId("tools_json", servers))
        // A name an installed package's tools go by is not given to a server the person adds.
        assertEquals("recipes2", newMcpServerId("Recipes", servers, packages = setOf("recipes")))

        assertTrue(deleteMcpServerConfig(context, weather))
        assertFalse(deleteMcpServerConfig(context, weather))
        assertTrue(loadMcpServers(context).isEmpty())
        assertNotNull(parseMcpServers("[{\"id\":\"a\",\"label\":\"A\",\"kind\":\"HTTP\",\"url\":\"https://a.test\"}]")?.single())
    }

    @After
    fun resetServer() = AppServerTesting.reset()

    @Test
    fun crossOriginEditWithStoredSecretsAndBlankFieldsIsRefusedWithoutMutatingState() {
        val id = saveSeededServer()
        val backend = RuntimeBackend(context)
        val crossHost = McpServerDraft(id, "Weather", McpServerKind.HTTP, url = "https://evil.test/mcp")
        val rejected = saveMcpServerDraft(context, crossHost) as McpSaveResult.Rejected
        assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, rejected.finding.code)
        assertEquals(listOf("evil.test"), rejected.finding.args)
        assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, backend.saveMcp(crossHost)?.code)

        val crossPort = McpServerDraft(id, "Weather", McpServerKind.HTTP, url = "https://weather.test:8443/mcp")
        assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, (saveMcpServerDraft(context, crossPort) as McpSaveResult.Rejected).finding.code)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))
        assertEquals(mapOf("key" to "q1"), McpSecrets.requestQuery(context, id))
    }

    @Test
    fun crossOriginEditClearsOrDropsUnreplacedSecretsWhileSameOriginKeepsThem() {
        val id = saveSeededServer()
        val sameOrigin = McpServerDraft(id, "Weather v2", McpServerKind.HTTP, url = "https://WEATHER.TEST:443/v2")
        assertTrue(saveMcpServerDraft(context, sameOrigin) is McpSaveResult.Saved)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))
        assertEquals(mapOf("key" to "q1"), McpSecrets.requestQuery(context, id))

        val invalidReplacement = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", token = "bad token")
        assertTrue(saveMcpServerDraft(context, invalidReplacement) is McpSaveResult.Rejected)
        assertEquals("https://WEATHER.TEST:443/v2", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("key" to "q1"), McpSecrets.requestQuery(context, id))

        val replaced = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", token = "secret-2")
        assertNull(RuntimeBackend(context).saveMcp(replaced))
        assertEquals("https://other.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("Authorization" to "Bearer secret-2"), McpSecrets.requestHeaders(context, id))
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())

        val cleared = McpServerDraft(id, "Cleared", McpServerKind.HTTP, url = "https://third.test/mcp", clearSecrets = true)
        assertTrue(saveMcpServerDraft(context, cleared) is McpSaveResult.Saved)
        assertEquals("https://third.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())
    }

    private fun saveSeededServer(): String = (saveMcpServerDraft(
        context,
        McpServerDraft(
            null,
            "Weather",
            McpServerKind.HTTP,
            url = "https://weather.test/mcp",
            token = "secret-1",
            headers = "X-Api-Key: k1",
            query = mapOf("key" to "q1"),
        ),
    ) as McpSaveResult.Saved).id
}
