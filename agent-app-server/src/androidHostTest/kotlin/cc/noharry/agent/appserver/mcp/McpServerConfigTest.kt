package cc.noharry.agent.appserver.mcp
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.R
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.McpSecretsView
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ServerInfo
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.CoreServerRoutes
import cc.noharry.agent.appserver.server.McpRoutes
import cc.noharry.agent.appserver.server.PluginAdditions
import cc.noharry.agent.appserver.server.PluginToolServer
import cc.noharry.agent.appserver.server.RouteTable
import cc.noharry.agent.appserver.server.RuntimeBackend
import cc.noharry.agent.appserver.server.ServerHub
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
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

    @Test
    fun crossOriginClearFailsWhenCredentialsCannotBeDeleted() {
        val id = saveSeededServer()
        val crossOriginClear = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)

        val rejectedViaHook = saveMcpServerDraft(context, crossOriginClear, deleteSecretFile = { false })
        assertTrue(rejectedViaHook is McpSaveResult.Rejected)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))

        val secretFile = McpSecrets.secretFileForTest(context, id, "https://weather.test/mcp")
        assertTrue(secretFile.delete())
        assertTrue(secretFile.mkdir())
        File(secretFile, "blocker").writeText("keep")
        try {
            val rejectedViaFs = saveMcpServerDraft(context, crossOriginClear)
            assertTrue(rejectedViaFs is McpSaveResult.Rejected)
            assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        } finally {
            secretFile.deleteRecursively()
        }
    }

    @Test
    fun interruptedCredentialRotationCannotExposeReplacementAtPreviousOrigin() {
        val id = saveSeededServer()
        val rotation = McpServerDraft(
            id = id,
            label = "Moved",
            kind = McpServerKind.HTTP,
            url = "https://other.test/mcp",
            token = "secret-b",
            headers = "X-Api-Key: kb",
            query = mapOf("key" to "qb"),
        )
        val crashed = runCatching {
            saveMcpServerDraft(context, rotation, commitServers = { _, _ -> throw IllegalStateException("simulated crash") })
        }.exceptionOrNull()
        assertTrue(crashed is IllegalStateException)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))
        assertEquals(mapOf("key" to "q1"), McpSecrets.requestQuery(context, id))

        val originAFile = McpSecrets.secretFileForTest(context, id, "https://weather.test/mcp")
        originAFile.writeText(
            """{"version":2,"serverId":"$id","origin":"https://other.test:443","token":"secret-b","headers":{"X-Api-Key":"kb"},"query":{"key":"qb"}}""",
        )
        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())
    }

    @Test
    fun distinctPreferredServerIdsCannotShareCredentialStorage() {
        val dash = saveServerWithPreferredId("a-b", "https://shared.test/mcp", "tok-dash", "X-Id: dash", mapOf("k" to "dash"))
        val under = saveServerWithPreferredId("a_b", "https://shared.test/mcp", "tok-under", "X-Id: under", mapOf("k" to "under"))
        val slash = saveServerWithPreferredId("foo/bar", "https://shared.test/mcp", "tok-slash", "X-Id: slash", mapOf("k" to "slash"))
        val colon = saveServerWithPreferredId("foo:bar", "https://shared.test/mcp", "tok-colon", "X-Id: colon", mapOf("k" to "colon"))

        assertEquals(listOf("a-b", "a_b", "foo/bar", "foo:bar"), listOf(dash, under, slash, colon))
        assertEquals(mapOf("X-Id" to "dash", "Authorization" to "Bearer tok-dash"), McpSecrets.requestHeaders(context, dash))
        assertEquals(mapOf("X-Id" to "under", "Authorization" to "Bearer tok-under"), McpSecrets.requestHeaders(context, under))
        assertEquals(mapOf("X-Id" to "slash", "Authorization" to "Bearer tok-slash"), McpSecrets.requestHeaders(context, slash))
        assertEquals(mapOf("X-Id" to "colon", "Authorization" to "Bearer tok-colon"), McpSecrets.requestHeaders(context, colon))
        assertEquals(mapOf("k" to "slash"), McpSecrets.requestQuery(context, slash))
        assertEquals(mapOf("k" to "colon"), McpSecrets.requestQuery(context, colon))

        assertTrue(saveMcpServerDraft(context, McpServerDraft(slash, "Slash", McpServerKind.HTTP, url = "https://shared.test/mcp", clearSecrets = true)) is McpSaveResult.Saved)
        assertTrue(McpSecrets.requestHeaders(context, slash).isEmpty())
        assertEquals(mapOf("X-Id" to "colon", "Authorization" to "Bearer tok-colon"), McpSecrets.requestHeaders(context, colon))
        assertEquals(mapOf("k" to "colon"), McpSecrets.requestQuery(context, colon))
    }

    @Test
    fun unreadableCredentialStoreDoesNotAuthorizeBlankCrossOriginSave() {
        val id = saveSeededServer()
        val secretFile = McpSecrets.secretFileForTest(context, id, "https://weather.test/mcp")
        secretFile.writeText("{corrupt-json")
        val blankMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://evil.test/mcp")

        assertTrue(saveMcpServerDraft(context, blankMove) is McpSaveResult.Rejected)
        assertNotNull(RuntimeBackend(context).saveMcp(blankMove))
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())

        assertTrue(secretFile.delete())
        assertTrue(secretFile.mkdir())
        try {
            assertTrue(saveMcpServerDraft(context, blankMove) is McpSaveResult.Rejected)
            assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        } finally {
            secretFile.deleteRecursively()
        }
    }

    @Test
    fun previousFormatCredentialRequiresSafeMigrationOrReentry() = runBlocking {
        val id = saveServerWithoutSecrets("weather", "https://weather.test/mcp")
        val legacyFile = writeLegacyFormatSecret(id, token = "legacy-tok", header = "X-Api-Key" to "legacy-k", query = "key" to "legacy-q")
        assertTrue(legacyFile.isFile)

        // Never silently bind or transmit an unverified previous-format credential.
        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())
        val snapshot = McpSecrets.snapshotForServer(context, id, "https://weather.test/mcp")
        assertTrue(snapshot.headers.isEmpty() && snapshot.query.isEmpty())

        // Inspection explicitly surfaces migration/re-entry instead of pretending credentials are absent.
        val inspected = McpSecrets.inspectForServer(context, id, "https://weather.test/mcp")
        assertTrue(inspected is McpSecrets.ReadResult.LegacyMigrationRequired && !inspected.colliding)
        val preview = loadMcpProviderTools(context, loadMcpProviders(context).single { it.id == id })
        assertTrue(preview is McpToolsResult.Unavailable)

        // Blank cross-origin AND blank same-origin edits are refused until migrated or cleared.
        val blankMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://evil.test/mcp")
        val moveRejected = saveMcpServerDraft(context, blankMove) as McpSaveResult.Rejected
        assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, moveRejected.finding.code)
        val sameOriginBlank = McpServerDraft(id, "Weather v2", McpServerKind.HTTP, url = "https://weather.test/v2")
        assertTrue(saveMcpServerDraft(context, sameOriginBlank) is McpSaveResult.Rejected)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)

        // Re-entering replacement credentials writes v2 origin-bound file without carrying over legacy headers/query and deletes legacy file.
        val replaced = McpServerDraft(id, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp", token = "fresh-tok")
        assertTrue(saveMcpServerDraft(context, replaced) is McpSaveResult.Saved)
        assertFalse(legacyFile.exists())
        assertEquals(mapOf("Authorization" to "Bearer fresh-tok"), McpSecrets.requestHeaders(context, id))
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())
    }

    @Test
    fun explicitClearRemovesUnambiguousPreviousFormatCredential() {
        val id = saveServerWithoutSecrets("weather", "https://weather.test/mcp")
        val legacyFile = writeLegacyFormatSecret(id, token = "legacy-tok", header = "X-Api-Key" to "legacy-k", query = "key" to "legacy-q")
        val clearDraft = McpServerDraft(id, "Weather", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)

        assertTrue(saveMcpServerDraft(context, clearDraft, deleteSecretFile = { false }) is McpSaveResult.Rejected)
        assertTrue(legacyFile.exists())
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)

        assertTrue(saveMcpServerDraft(context, clearDraft) is McpSaveResult.Saved)
        assertFalse("Explicit clear must delete unambiguous previous-format file", legacyFile.exists())
        assertEquals("https://other.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertTrue(McpSecrets.inspectForServer(context, id, "https://other.test/mcp") is McpSecrets.ReadResult.Missing)

        // Server deletion also removes unambiguous previous-format files.
        val second = saveServerWithoutSecrets("maps", "https://maps.test/mcp")
        val secondLegacy = writeLegacyFormatSecret(second, token = "maps-tok")
        assertTrue(deleteMcpServerChecked(context, second) is McpDeleteResult.Deleted)
        assertFalse(secondLegacy.exists())
    }

    @Test
    fun collidingLegacyIdsNeverAdoptEachOthersCredentials() {
        val slash = saveServerWithoutSecrets("foo/bar", "https://slash.test/mcp")
        val colon = saveServerWithoutSecrets("foo:bar", "https://colon.test/mcp")
        val sharedLegacy = writeLegacyFormatSecret(slash, token = "ambiguous-tok", header = "X-Api-Key" to "ambiguous-k")
        assertEquals(sharedLegacy, McpSecrets.legacyFileForTest(context, colon))

        // Neither server adopts or transmits the ambiguous legacy file.
        assertTrue(McpSecrets.requestHeaders(context, slash).isEmpty())
        assertTrue(McpSecrets.requestHeaders(context, colon).isEmpty())
        val slashInspect = McpSecrets.inspectForServer(context, slash, "https://slash.test/mcp")
        val colonInspect = McpSecrets.inspectForServer(context, colon, "https://colon.test/mcp")
        assertTrue(slashInspect is McpSecrets.ReadResult.LegacyMigrationRequired && slashInspect.colliding)
        assertTrue(colonInspect is McpSecrets.ReadResult.LegacyMigrationRequired && colonInspect.colliding)
        assertTrue(saveMcpServerDraft(context, McpServerDraft(slash, "Slash", McpServerKind.HTTP, url = "https://evil.test/mcp")) is McpSaveResult.Rejected)

        // Explicit clear on one colliding server must NOT erase the shared legacy file.
        assertTrue(saveMcpServerDraft(context, McpServerDraft(slash, "Slash", McpServerKind.HTTP, url = "https://slash.test/mcp", clearSecrets = true)) is McpSaveResult.Saved)
        assertTrue("Colliding legacy file must not be erased by one server's clear", sharedLegacy.exists())

        // Re-entering credentials on slash binds only slash without erasing shared legacy or exposing anything to colon.
        assertTrue(saveMcpServerDraft(context, McpServerDraft(slash, "Slash", McpServerKind.HTTP, url = "https://slash.test/mcp", token = "slash-v2")) is McpSaveResult.Saved)
        assertTrue(sharedLegacy.exists())
        assertEquals(mapOf("Authorization" to "Bearer slash-v2"), McpSecrets.requestHeaders(context, slash))
        assertTrue(McpSecrets.requestHeaders(context, colon).isEmpty())

        // Deleting slash while colon still exists must leave shared legacy intact.
        assertTrue(deleteMcpServerChecked(context, slash) is McpDeleteResult.Deleted)
        assertTrue(sharedLegacy.exists())
        assertTrue(McpSecrets.requestHeaders(context, colon).isEmpty())
    }

    @Test
    fun failedPreferenceCommitAfterClearPreservesPreviousCredentials() {
        val id = saveSeededServer()
        val clearMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)

        val rejected = saveMcpServerDraft(context, clearMove, commitServers = { _, _ -> false })
        assertTrue(rejected is McpSaveResult.Rejected)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))
        assertEquals(mapOf("key" to "q1"), McpSecrets.requestQuery(context, id))

        // Delete with failed preference commit also restores credentials and preserves server.
        val deleteFailed = deleteMcpServerChecked(context, id, commitServers = { _, _ -> false })
        assertTrue(deleteFailed is McpDeleteResult.Failed)
        assertEquals("https://weather.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))
    }

    @Test
    fun failedOldOriginCleanupCannotReturnUnqualifiedSuccess() {
        val id = saveSeededServer()
        val oldOriginFile = McpSecrets.secretFileForTest(context, id, "https://weather.test/mcp")
        val moveDraft = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", token = "secret-2")

        val result = saveMcpServerDraft(context, moveDraft, deleteSecretFile = { false })
        assertTrue("Expected CleanupFailed instead of Saved, got $result", result is McpSaveResult.CleanupFailed)
        assertTrue(oldOriginFile.exists())
        assertEquals("https://other.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertEquals(mapOf("Authorization" to "Bearer secret-2"), McpSecrets.requestHeaders(context, id))
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())

        // RuntimeSession / RuntimeBackend also report cleanup failure instead of returning null.
        val newOriginFile = McpSecrets.secretFileForTest(context, id, "https://other.test/mcp")
        assertTrue(newOriginFile.delete() && newOriginFile.mkdir())
        File(newOriginFile, "blocker").writeText("keep")
        try {
            val thirdMove = McpServerDraft(id, "Third", McpServerKind.HTTP, url = "https://third.test/mcp", token = "secret-3")
            val finding = RuntimeBackend(context).saveMcp(thirdMove)
            assertNotNull("Expected cleanup failure finding from RuntimeBackend.saveMcp", finding)
            assertEquals(mapOf("Authorization" to "Bearer secret-3"), McpSecrets.requestHeaders(context, id))
        } finally {
            newOriginFile.deleteRecursively()
        }
    }

    @Test
    fun deleteServerReportsCredentialDeletionFailure() {
        val id = saveSeededServer()
        val failedViaHook = deleteMcpServerChecked(context, id, deleteSecretFile = { false })
        assertTrue(failedViaHook is McpDeleteResult.Failed)
        assertEquals(1, loadMcpServers(context).size)
        assertEquals(mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), McpSecrets.requestHeaders(context, id))

        val secretFile = McpSecrets.secretFileForTest(context, id, "https://weather.test/mcp")
        assertTrue(secretFile.delete() && secretFile.mkdir())
        File(secretFile, "blocker").writeText("keep")
        try {
            assertFalse(deleteMcpServerConfig(context, id))
            val rpcError = runCatching { RuntimeSession.deleteMcpServer(context, id) }.exceptionOrNull() as? JsonRpcException
            assertNotNull("Expected JsonRpcException from RuntimeSession.deleteMcpServer", rpcError)
            assertEquals(JsonRpcErrorCodes.STORAGE_FAILED, rpcError!!.code)
            val backendError = runCatching { RuntimeBackend(context).deleteMcp(id) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonRpcErrorCodes.STORAGE_FAILED, backendError?.code)
            assertEquals(1, loadMcpServers(context).size)
        } finally {
            secretFile.deleteRecursively()
        }
    }

    @Test
    fun failedCredentialRollbackIsReported() {
        val id = saveSeededServer()
        val expectedRollbackMsg = context.getString(R.string.mcp_secrets_rollback_failed)

        // Clear + failed preference commit + failed byte restoration must surface explicit rollback failure.
        val clearDraft = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)
        val clearRollbackFail = saveMcpServerDraft(
            context,
            clearDraft,
            commitServers = { _, _ -> false },
            writeSecretBytes = { _, _ -> throw IOException("simulated restore failure") },
        ) as McpSaveResult.Rejected
        assertEquals(expectedRollbackMsg, clearRollbackFail.reason)

        // Replacement write + failed preference commit + failed delete rollback must surface explicit rollback failure.
        val id2 = saveServerWithPreferredId("alpha", "https://alpha.test/mcp", "tok-a", "X-Api-Key: ka", mapOf("k" to "qa"))
        val replaceMove = McpServerDraft(id2, "Beta", McpServerKind.HTTP, url = "https://beta.test/mcp", token = "tok-b")
        val replaceRollbackFail = saveMcpServerDraft(
            context,
            replaceMove,
            commitServers = { _, _ -> false },
            deleteSecretFile = { false },
        ) as McpSaveResult.Rejected
        assertEquals(expectedRollbackMsg, replaceRollbackFail.reason)
        assertEquals("https://alpha.test/mcp", loadMcpServers(context).single { it.id == id2 }.url)
        assertEquals(mapOf("X-Api-Key" to "ka", "Authorization" to "Bearer tok-a"), McpSecrets.requestHeaders(context, id2))
        assertNotNull(McpSecretsStore.restoreRawBytes(context, id2, "https://beta.test:443", bytes = null, deleteFile = { false }))
    }

    @Test
    fun failedCommitAfterMemoryMutationRestoresPreviousServerList() {
        // First server creation when preferences were initially absent must remove the uncommitted entry.
        val firstDraft = McpServerDraft(null, "First", McpServerKind.HTTP, url = "https://first.test/mcp")
        assertTrue(saveMcpServerDraft(context, firstDraft, commitServers = ::mutatePrefsInMemoryThenFailCommit) is McpSaveResult.Rejected)
        assertTrue(loadMcpServers(context).isEmpty())

        val id = saveSeededServer()
        val expectedHeaders = mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1")
        val expectedQuery = mapOf("key" to "q1")

        // Config-only save, replacement save, clear save, and delete must all restore previous in-memory preferences.
        val configOnly = McpServerDraft(id, "Renamed", McpServerKind.HTTP, url = "https://weather.test/v2")
        assertTrue(saveMcpServerDraft(context, configOnly, commitServers = ::mutatePrefsInMemoryThenFailCommit) is McpSaveResult.Rejected)
        assertRestoredSeededServer(id, expectedHeaders, expectedQuery)

        val replaceMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", token = "secret-2")
        assertTrue(saveMcpServerDraft(context, replaceMove, commitServers = ::mutatePrefsInMemoryThenFailCommit) is McpSaveResult.Rejected)
        assertRestoredSeededServer(id, expectedHeaders, expectedQuery)
        assertFalse(McpSecrets.secretFileForTest(context, id, "https://other.test/mcp").exists())

        val clearMove = McpServerDraft(id, "Cleared", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)
        assertTrue(saveMcpServerDraft(context, clearMove, commitServers = ::mutatePrefsInMemoryThenFailCommit) is McpSaveResult.Rejected)
        assertRestoredSeededServer(id, expectedHeaders, expectedQuery)

        assertTrue(deleteMcpServerChecked(context, id, commitServers = ::mutatePrefsInMemoryThenFailCommit) is McpDeleteResult.Failed)
        assertRestoredSeededServer(id, expectedHeaders, expectedQuery)

        // Preference rollback failure must be explicitly reported.
        val prefRollbackFail = saveMcpServerDraft(
            context,
            configOnly,
            commitServers = ::mutatePrefsInMemoryThenFailCommit,
            restoreRawServers = { _, _ -> false },
        ) as McpSaveResult.Rejected
        assertEquals(context.getString(R.string.mcp_server_rollback_failed), prefRollbackFail.reason)
    }

    @Test
    fun failedDeleteCommitCannotRemoveServerFromLiveProviderState() {
        val draft = McpServerDraft(
            null,
            "Weather",
            McpServerKind.HTTP,
            url = "https://weather.test/mcp",
            token = "secret-1",
            headers = "X-Api-Key: k1",
            query = mapOf("key" to "q1"),
        )
        assertNull(RuntimeSession.saveMcpServer(context, draft))
        val id = loadMcpServers(context).single().id
        assertTrue(RuntimeSession.chosen(context).second.any { it.id == id })

        val error = runCatching {
            RuntimeSession.deleteMcpServer(context, id, commitServers = ::mutatePrefsInMemoryThenFailCommit)
        }.exceptionOrNull() as? JsonRpcException
        assertNotNull(error)
        assertEquals(JsonRpcErrorCodes.STORAGE_FAILED, error!!.code)
        assertTrue("Server must remain in live provider state after failed delete commit", RuntimeSession.chosen(context).second.any { it.id == id })
        assertRestoredSeededServer(id, mapOf("X-Api-Key" to "k1", "Authorization" to "Bearer secret-1"), mapOf("key" to "q1"))

        // Even if preference restoration also fails without restoring memory, live provider state must not drop the server.
        val doubleFail = runCatching {
            RuntimeSession.deleteMcpServer(
                context,
                id,
                commitServers = ::mutatePrefsInMemoryThenFailCommit,
                restoreRawServers = { _, _ -> false },
            )
        }.exceptionOrNull() as? JsonRpcException
        assertNotNull(doubleFail)
        assertEquals(JsonRpcErrorCodes.STORAGE_FAILED, doubleFail!!.code)
        assertEquals(context.getString(R.string.mcp_server_rollback_failed), doubleFail.message)
        assertTrue(RuntimeSession.chosen(context).second.any { it.id == id })
    }

    @Test
    fun punctuationOnlyLegacyIdRequiresMigrationAndCheckedClear() = runBlocking {
        val id = saveServerWithoutSecrets("---", "https://punct.test/mcp")
        assertEquals("---", id)
        val legacyFile = writeLegacyFormatSecret(id, token = "punct-tok", header = "X-Api-Key" to "punct-k", query = "key" to "punct-q")
        assertEquals(".json", legacyFile.name)
        assertTrue(legacyFile.isFile)

        assertTrue(McpSecrets.requestHeaders(context, id).isEmpty())
        assertTrue(McpSecrets.requestQuery(context, id).isEmpty())
        val inspected = McpSecrets.inspectForServer(context, id, "https://punct.test/mcp")
        assertTrue(inspected is McpSecrets.ReadResult.LegacyMigrationRequired && !inspected.colliding)
        assertTrue(loadMcpProviderTools(context, loadMcpProviders(context).single { it.id == id }) is McpToolsResult.Unavailable)

        assertTrue(saveMcpServerDraft(context, McpServerDraft(id, "Punct v2", McpServerKind.HTTP, url = "https://punct.test/v2")) is McpSaveResult.Rejected)
        val crossMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://evil.test/mcp")
        assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, (saveMcpServerDraft(context, crossMove) as McpSaveResult.Rejected).finding.code)

        val clearDraft = McpServerDraft(id, "Punct", McpServerKind.HTTP, url = "https://other.test/mcp", clearSecrets = true)
        assertTrue(saveMcpServerDraft(context, clearDraft, deleteSecretFile = { false }) is McpSaveResult.Rejected)
        assertTrue(legacyFile.exists())
        assertEquals("https://punct.test/mcp", loadMcpServers(context).single { it.id == id }.url)

        assertTrue(saveMcpServerDraft(context, clearDraft) is McpSaveResult.Saved)
        assertFalse("Checked clear must remove unambiguous .json legacy credential", legacyFile.exists())
        assertEquals("https://other.test/mcp", loadMcpServers(context).single { it.id == id }.url)
        assertTrue(McpSecrets.inspectForServer(context, id, "https://other.test/mcp") is McpSecrets.ReadResult.Missing)
    }

    @Test
    fun emptySanitizedLegacyKeyCollisionCannotAdoptOrEraseAnotherServersCredential() {
        val dash = saveServerWithoutSecrets("---", "https://dash.test/mcp")
        val slash = saveServerWithoutSecrets("///", "https://slash.test/mcp")
        val sharedLegacy = writeLegacyFormatSecret(dash, token = "shared-tok", header = "X-Api-Key" to "shared-k")
        assertEquals(".json", sharedLegacy.name)
        assertEquals(sharedLegacy, McpSecrets.legacyFileForTest(context, slash))

        assertTrue(McpSecrets.requestHeaders(context, dash).isEmpty())
        assertTrue(McpSecrets.requestHeaders(context, slash).isEmpty())
        val dashInspect = McpSecrets.inspectForServer(context, dash, "https://dash.test/mcp")
        val slashInspect = McpSecrets.inspectForServer(context, slash, "https://slash.test/mcp")
        assertTrue(dashInspect is McpSecrets.ReadResult.LegacyMigrationRequired && dashInspect.colliding)
        assertTrue(slashInspect is McpSecrets.ReadResult.LegacyMigrationRequired && slashInspect.colliding)
        assertTrue(saveMcpServerDraft(context, McpServerDraft(dash, "Dash", McpServerKind.HTTP, url = "https://evil.test/mcp")) is McpSaveResult.Rejected)

        // Explicit clear on one server must NOT erase shared .json.
        assertTrue(saveMcpServerDraft(context, McpServerDraft(dash, "Dash", McpServerKind.HTTP, url = "https://dash.test/mcp", clearSecrets = true)) is McpSaveResult.Saved)
        assertTrue(sharedLegacy.exists())

        // Re-entering credentials on dash isolates dash without erasing .json or exposing credentials to slash.
        assertTrue(saveMcpServerDraft(context, McpServerDraft(dash, "Dash", McpServerKind.HTTP, url = "https://dash.test/mcp", token = "dash-v2")) is McpSaveResult.Saved)
        assertTrue(sharedLegacy.exists())
        assertEquals(mapOf("Authorization" to "Bearer dash-v2"), McpSecrets.requestHeaders(context, dash))
        assertTrue(McpSecrets.requestHeaders(context, slash).isEmpty())

        // Deleting dash while slash remains must keep .json intact.
        assertTrue(deleteMcpServerChecked(context, dash) is McpDeleteResult.Deleted)
        assertTrue(sharedLegacy.exists())
        assertTrue(McpSecrets.requestHeaders(context, slash).isEmpty())
    }

    @Test
    fun legacyMigrationRequiredStatusDoesNotPromiseReusableSavedCredentials() = runBlocking {
        val id = saveServerWithoutSecrets("weather", "https://weather.test/mcp")
        writeLegacyFormatSecret(id, token = "legacy-tok", header = "X-Api-Key" to "legacy-k", query = "key" to "legacy-q")
        val routes = installMcpRoutes()

        val status = routes.call(McpRequests.STATUS, Empty)
        assertEquals(McpSecretsView(), status.secrets[id])

        val preview = routes.call(McpRequests.TOOLS, IdParams(id))
        assertEquals(text(context.getString(R.string.mcp_secrets_migration_required)), preview.unavailable)

        val sameOriginBlank = McpServerDraft(id, "Weather v2", McpServerKind.HTTP, url = "https://weather.test/v2")
        val rejected = saveMcpServerDraft(context, sameOriginBlank) as McpSaveResult.Rejected
        assertEquals(context.getString(R.string.mcp_secrets_migration_required), rejected.reason)

        // Once re-entered and migrated to v2, status advertises reusable saved credentials normally.
        val migrated = McpServerDraft(id, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp", token = "fresh-tok", headers = "X-Api-Key: k2", query = mapOf("k" to "q2"))
        assertTrue(saveMcpServerDraft(context, migrated) is McpSaveResult.Saved)
        val afterStatus = routes.call(McpRequests.STATUS, Empty)
        assertEquals(McpSecretsView(token = true, headers = 1, query = true), afterStatus.secrets[id])
    }

    @Test
    fun failedEnableCommitReturnsStorageFailedWithoutRefreshingDisabledServer() = runBlocking {
        assertNull(RuntimeSession.saveMcpServer(context, McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp")))
        val id = loadMcpServers(context).single().id
        RuntimeSession.setMcpProviderEnabled(context, id, false)
        assertFalse(loadMcpServers(context).single { it.id == id }.enabled)
        assertFalse(McpToolCatalogs.hasCacheForTest(id))

        val switches = CopyOnWriteArrayList<Pair<String, Boolean>>()
        McpToolCatalogs.onServerSwitchForTest = { server, on -> switches += server.id to on }

        val error = withCoreServerRoutes(commitServers = ::mutatePrefsInMemoryThenFailCommit) { routes ->
            runCatching { callSetMcpEnabled(routes, id, true) }.exceptionOrNull() as? JsonRpcException
        }
        assertStorageFailureWithMessage(error, context.getString(R.string.mcp_server_save_failed))
        assertFalse(loadMcpServers(context).single { it.id == id }.enabled)
        assertFalse(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        assertTrue("Failed enable commit must not trigger catalog refresh", switches.isEmpty())
        assertFalse("Failed enable commit must not allocate catalog cache", McpToolCatalogs.hasCacheForTest(id))

        // Positive control: a committed enable succeeds and triggers onServerSwitch with committed state.
        withCoreServerRoutes { routes -> assertEquals(Empty, callSetMcpEnabled(routes, id, true)) }
        assertTrue(loadMcpServers(context).single { it.id == id }.enabled)
        assertTrue(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        assertEquals(listOf(id to true), switches)
        assertTrue(McpToolCatalogs.hasCacheForTest(id))
    }

    @Test
    fun failedDisableCommitCannotReportSuccessfulDisable() = runBlocking {
        assertNull(RuntimeSession.saveMcpServer(context, McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp")))
        val id = loadMcpServers(context).single().id
        assertTrue(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)

        val switches = CopyOnWriteArrayList<Pair<String, Boolean>>()
        McpToolCatalogs.onServerSwitchForTest = { server, on -> switches += server.id to on }

        val commitFail = withCoreServerRoutes(commitServers = ::mutatePrefsInMemoryThenFailCommit) { routes ->
            runCatching { callSetMcpEnabled(routes, id, false) }.exceptionOrNull() as? JsonRpcException
        }
        assertStorageFailureWithMessage(commitFail, context.getString(R.string.mcp_server_save_failed))
        assertTrue(loadMcpServers(context).single { it.id == id }.enabled)
        assertTrue(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        assertTrue("Failed disable commit must not call onServerSwitch", switches.isEmpty())

        // Even when rollback also fails, the route fails and live provider state stays enabled.
        val doubleFail = withCoreServerRoutes(
            commitServers = ::mutatePrefsInMemoryThenFailCommit,
            restoreRawServers = { _, _ -> false },
        ) { routes ->
            runCatching { callSetMcpEnabled(routes, id, false) }.exceptionOrNull() as? JsonRpcException
        }
        assertStorageFailureWithMessage(doubleFail, context.getString(R.string.mcp_server_rollback_failed))
        assertTrue(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        assertTrue(switches.isEmpty())
    }

    @Test
    fun failedEnablePreferenceRollbackReportsRollbackFailure() = runBlocking {
        assertNull(RuntimeSession.saveMcpServer(context, McpServerDraft(null, "Weather", McpServerKind.HTTP, url = "https://weather.test/mcp")))
        val id = loadMcpServers(context).single().id
        RuntimeSession.setMcpProviderEnabled(context, id, false)

        val direct = setMcpServerEnabled(
            context, id, true,
            commitServers = ::mutatePrefsInMemoryThenFailCommit,
            restoreRawServers = { _, _ -> false },
        ) as McpToggleResult.Failed
        assertEquals(context.getString(R.string.mcp_server_rollback_failed), direct.reason)

        // Restore clean disabled preference before exercising the full route/session path.
        assertTrue(setMcpServerEnabled(context, id, false) is McpToggleResult.Updated)
        assertFalse(RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        val switches = CopyOnWriteArrayList<Pair<String, Boolean>>()
        McpToolCatalogs.onServerSwitchForTest = { server, on -> switches += server.id to on }

        val rpcError = withCoreServerRoutes(
            commitServers = ::mutatePrefsInMemoryThenFailCommit,
            restoreRawServers = { _, _ -> false },
        ) { routes ->
            runCatching { callSetMcpEnabled(routes, id, true) }.exceptionOrNull() as? JsonRpcException
        }
        assertStorageFailureWithMessage(rpcError, context.getString(R.string.mcp_server_rollback_failed))
        assertFalse("Live provider state must not flip on failed enable rollback", RuntimeSession.chosen(context).second.single { it.id == id }.enabled)
        assertTrue(switches.isEmpty())
        assertFalse(McpToolCatalogs.hasCacheForTest(id))
    }

    @Test
    fun unknownServerEditDoesNotAllocateCatalogEntry() {
        val unknownEditId = "unknown-server-edit"
        val unknownOpsId = "unknown-server-ops"
        assertFalse(McpToolCatalogs.hasCacheForTest(unknownEditId))
        assertFalse(McpToolCatalogs.hasCacheForTest(unknownOpsId))

        val finding = RuntimeSession.saveMcpServer(
            context,
            McpServerDraft(unknownEditId, "Ghost", McpServerKind.HTTP, url = "https://ghost.test/mcp"),
        )
        assertEquals(text(context.getString(R.string.mcp_server_deleted)), finding)
        assertFalse(McpToolCatalogs.hasCacheForTest(unknownEditId))

        McpToolCatalogs.invalidate(unknownOpsId)
        McpToolCatalogs.onServerChanged(context, unknownOpsId)
        RuntimeSession.setMcpProviderEnabled(context, unknownOpsId, false)
        RuntimeSession.deleteMcpServer(context, unknownOpsId)
        assertFalse(McpToolCatalogs.hasCacheForTest(unknownOpsId))
    }

    @Test
    fun configOnlyCommitFailureDoesNotReportTokenSaveFailure() {
        val id = saveSeededServer()
        val tokenFailed = context.getString(R.string.mcp_token_save_failed)
        val serverFailed = context.getString(R.string.mcp_server_save_failed)
        assertFalse(tokenFailed == serverFailed)

        val configOnly = McpServerDraft(id, "Renamed", McpServerKind.HTTP, url = "https://weather.test/v2")
        val configRejected = saveMcpServerDraft(context, configOnly, commitServers = ::mutatePrefsInMemoryThenFailCommit) as McpSaveResult.Rejected
        assertEquals(serverFailed, configRejected.reason)
        assertEquals(text(serverFailed), RuntimeSession.saveMcpServer(context, configOnly, commitServers = ::mutatePrefsInMemoryThenFailCommit))

        val deleteFailed = deleteMcpServerChecked(context, id, commitServers = ::mutatePrefsInMemoryThenFailCommit) as McpDeleteResult.Failed
        assertEquals(serverFailed, deleteFailed.reason)

        val toggleFailed = setMcpServerEnabled(context, id, false, commitServers = ::mutatePrefsInMemoryThenFailCommit) as McpToggleResult.Failed
        assertEquals(serverFailed, toggleFailed.reason)

        val clearDraft = McpServerDraft(id, "Cleared", McpServerKind.HTTP, url = "https://weather.test/v2", clearSecrets = true)
        val clearRejected = saveMcpServerDraft(context, clearDraft, commitServers = ::mutatePrefsInMemoryThenFailCommit) as McpSaveResult.Rejected
        assertEquals(serverFailed, clearRejected.reason)

        // Credential-save operations still report mcp_token_save_failed.
        val tokenMove = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://other.test/mcp", token = "secret-2")
        val tokenRejected = saveMcpServerDraft(context, tokenMove, commitServers = ::mutatePrefsInMemoryThenFailCommit) as McpSaveResult.Rejected
        assertEquals(tokenFailed, tokenRejected.reason)
    }

    private suspend fun <T> withCoreServerRoutes(
        commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
        restoreRawServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
        block: suspend (CoreServerRoutes) -> T,
    ): T {
        val backend = RuntimeBackend(context, commitMcpServers = commitServers, restoreMcpServers = restoreRawServers)
        val hub = ServerHub(backend, backend, Dispatchers.Unconfined, CoroutineScope(Job()), ServerInfo("test"))
        return try {
            block(hub.routes)
        } finally {
            hub.closeForTests()
        }
    }

    private suspend fun callSetMcpEnabled(routes: CoreServerRoutes, id: String, enabled: Boolean): Empty {
        val params = ProtocolJson.encodeToJsonElement(EnabledParams.serializer(), EnabledParams(id, enabled))
        val result = routes.handle(JsonRpcRequest(JsonPrimitive(1), SettingsRequests.MCP_SET_ENABLED.name, params))
        return ProtocolJson.decodeFromJsonElement(Empty.serializer(), result)
    }

    private fun assertStorageFailureWithMessage(error: JsonRpcException?, expectedMessage: String) {
        assertNotNull("Expected JsonRpcException", error)
        assertEquals(JsonRpcErrorCodes.STORAGE_FAILED, error!!.code)
        assertEquals(expectedMessage, error.message)
        assertNotNull("Expected Finding data on JsonRpcException", error.data)
        assertEquals(text(expectedMessage), ProtocolJson.decodeFromJsonElement(Finding.serializer(), error.data!!))
    }

    private fun mutatePrefsInMemoryThenFailCommit(ctx: Context, servers: List<McpServer>): Boolean {
        storeMcpServers(ctx, servers)
        return false
    }

    private fun assertRestoredSeededServer(id: String, expectedHeaders: Map<String, String>, expectedQuery: Map<String, String>) {
        val restored = loadMcpServers(context).single { it.id == id }
        assertEquals("Weather", restored.label)
        assertEquals("https://weather.test/mcp", restored.url)
        assertEquals(expectedHeaders, McpSecrets.requestHeaders(context, id))
        assertEquals(expectedQuery, McpSecrets.requestQuery(context, id))
    }

    private class InstalledRouteHarness {
        private val handlers = HashMap<String, suspend (JsonRpcRequest) -> JsonElement>()
        val table = object : RouteTable {
            override fun <P, R> on(method: RequestMethod<P, R>, block: suspend (P) -> R) {
                handlers[method.name] = { req -> resultOf(method, block(req.paramsOf(method))) }
            }
        }

        suspend fun <P, R> call(method: RequestMethod<P, R>, params: P): R {
            val encoded = ProtocolJson.encodeToJsonElement(method.params, params)
            val result = requireNotNull(handlers[method.name]).invoke(JsonRpcRequest(JsonPrimitive(1), method.name, encoded))
            return ProtocolJson.decodeFromJsonElement(method.result, result)
        }
    }

    private fun installMcpRoutes(): InstalledRouteHarness = InstalledRouteHarness().also { harness ->
        with(McpRoutes(context)) { harness.table.install() }
    }

    private fun saveServerWithoutSecrets(preferredId: String, url: String): String = (saveMcpServerDraft(
        context,
        McpServerDraft(null, preferredId, McpServerKind.HTTP, url = url, preferredId = preferredId),
    ) as McpSaveResult.Saved).id

    private fun writeLegacyFormatSecret(
        id: String,
        token: String = "",
        header: Pair<String, String>? = null,
        query: Pair<String, String>? = null,
    ): File {
        val file = McpSecrets.legacyFileForTest(context, id)
        file.parentFile?.mkdirs()
        val headersJson = header?.let { """{"${it.first}":"${it.second}"}""" } ?: "{}"
        val queryJson = query?.let { """{"${it.first}":"${it.second}"}""" } ?: "{}"
        file.writeText("""{"token":"$token","headers":$headersJson,"query":$queryJson}""", Charsets.UTF_8)
        return file
    }

    private fun saveServerWithPreferredId(
        preferredId: String,
        url: String,
        token: String,
        headers: String,
        query: Map<String, String>,
    ): String = (saveMcpServerDraft(
        context,
        McpServerDraft(null, preferredId, McpServerKind.HTTP, url = url, token = token, headers = headers, query = query, preferredId = preferredId),
    ) as McpSaveResult.Saved).id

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
