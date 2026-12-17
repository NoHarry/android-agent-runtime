@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package cc.noharry.agent.mcp

import cc.noharry.agent.kit.internal.KitSha256
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolDescriptor
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpCapabilitiesAndCatalogCacheTest {
    @Test
    fun multimodalImagesStripBase64ComputeSha256AndEnforce4MiBAndMimeGuards() = runTest {
        val validBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val validBase64 = Base64.encode(validBytes)
        val oversizedBase64 = Base64.encode(ByteArray(MAX_MCP_IMAGE_BYTES + 32) { 7 })
        val svgBase64 = Base64.encode("<svg/>".encodeToByteArray())
        val payload = buildJsonObject {
            put(
                "content",
                buildJsonArray {
                    add(buildJsonObject { put("type", "image"); put("mimeType", "image/png"); put("data", validBase64) })
                    add(buildJsonObject { put("type", "image"); put("mimeType", "image/jpeg"); put("data", oversizedBase64) })
                    add(buildJsonObject { put("type", "image"); put("mimeType", "image/svg+xml"); put("data", svgBase64) })
                    add(
                        buildJsonObject {
                            put("type", "resource_link")
                            put("uri", "file:///report.pdf")
                            put("name", "report.pdf")
                            put("mimeType", "application/pdf")
                        },
                    )
                },
            )
            put("structuredContent", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive("two")) })
            put("isError", false)
        }
        val transport = RecordingStreamTransport { req ->
            val structured = buildJsonObject { put("values", payload.getValue("structuredContent")) }
            val wireResult = JsonObject(payload + ("structuredContent" to structured))
            jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":$wireResult}""")
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        val provider = McpToolProvider(client, serverId = "vision")

        val result = provider.callTool("capture", "{}", ToolCallContext("s", "r", "q"))

        assertTrue(result.success)
        assertEquals(1, result.images.size)
        assertEquals(KitSha256.hex(validBytes), result.images.single().sha256)
        assertEquals("image/png", result.images.single().mediaType)
        assertFalse(result.resultJson.contains(validBase64))
        assertFalse(result.resultJson.contains(oversizedBase64.take(64)))
        assertTrue(result.resultJson.contains("exceeds_4mib_limit"))
        assertTrue(result.resultJson.contains("unsupported_media_type"))
        assertTrue(result.resultJson.contains("resource_link"))
        assertTrue(result.resultJson.contains("file:///report.pdf"))

        assertLinkedResourceAndRawOutput(payload)
    }

    private fun assertLinkedResourceAndRawOutput(payload: JsonObject) {
        val parsed = parseMcpToolCallOutput(payload, serverId = "vision", toolName = "capture")
        assertIs<JsonArray>(parsed.structuredContent)
        assertTrue(parsed.content.any { it is McpContentBlock.ResourceLink && it.uri == "file:///report.pdf" })
        val primitiveStructured = parseMcpToolCallOutput(buildJsonObject { put("structuredContent", 42) })
        assertEquals(JsonPrimitive(42), primitiveStructured.structuredContent)
    }

    @Test
    fun resourcesAndPromptsFullApiAndToolAnnotationsPropagate() = runTest {
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when (req.rpcMethod()) {
                McpMethods.TOOLS_LIST -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"delete_row","description":"Deletes a row","inputSchema":{"type":"object"},"annotations":{"title":"Delete Row","readOnlyHint":false,"destructiveHint":true,"idempotentHint":true,"openWorldHint":false}}]}}""",
                )
                McpMethods.RESOURCES_LIST -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"resources":[{"uri":"mem://doc/1","name":"Doc 1","description":"First","mimeType":"text/plain"}]}}""",
                )
                McpMethods.RESOURCES_READ -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"contents":[{"uri":"mem://doc/1","text":"hello","mimeType":"text/plain"}]}}""",
                )
                McpMethods.RESOURCES_TEMPLATES_LIST -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"resourceTemplates":[{"uriTemplate":"mem://doc/{id}","name":"DocTemplate"}]}}""",
                )
                McpMethods.PROMPTS_LIST -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"prompts":[{"name":"review","description":"Code review","arguments":[{"name":"lang","required":true}]}]}}""",
                )
                McpMethods.PROMPTS_GET -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"description":"Review prompt","messages":[{"role":"user","content":{"type":"text","text":"Review Kotlin"}}]}}""",
                )
                else -> error("Unexpected ${req.rpcMethod()}")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        val provider = McpToolProvider(client, serverId = "docs")

        val tool = provider.listTools().single()
        assertEquals(
            ToolAnnotations(title = "Delete Row", readOnlyHint = false, destructiveHint = true, idempotentHint = true, openWorldHint = false),
            tool.annotations,
        )
        assertEquals("MUTATING", tool.effectKind)
        assertEquals("mem://doc/1", provider.listResources().single().uri)
        val textContent = assertIs<McpResourceContent.Text>(provider.readResource("mem://doc/1").contents.single())
        assertEquals("hello", textContent.text)
        assertEquals("mem://doc/{id}", provider.listResourceTemplates().single().uriTemplate)
        assertEquals("review", provider.listPrompts().single().name)
        val prompt = provider.getPrompt("review", mapOf("lang" to "kotlin"))
        assertEquals("Review prompt", prompt.description)
        assertEquals("Review Kotlin", assertIs<McpContentBlock.Text>(prompt.messages.single().content).text)
    }

    @Test
    fun catalogCacheRespectsTtlScopeAndGenerationInvalidationUnderStaleInFlightFetch() = runTest {
        var now = 0L
        val cache = McpCatalogCache<String>(ttlMs = 1_000L, cacheScope = McpCacheScope.SESSION, nowMillis = { now })
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()

        val staleJob = async {
            cache.getResult("session-a") {
                started.complete(Unit)
                gate.await()
                McpListingResult.Success(listOf("stale"))
            }
        }
        started.await()
        cache.invalidate("session-a")
        val fresh = assertIs<McpListingResult.Success<String>>(
            cache.getResult("session-a") { McpListingResult.Success(listOf("fresh")) },
        )
        assertEquals(listOf("fresh"), fresh.items)
        gate.complete(Unit)
        staleJob.await()

        val afterStale = assertIs<McpListingResult.Success<String>>(
            cache.getResult("session-a") { McpListingResult.Success(listOf("should-not-run")) },
        )
        assertEquals(listOf("fresh"), afterStale.items)

        val otherSession = assertIs<McpListingResult.Success<String>>(
            cache.getResult("session-b") { McpListingResult.Success(listOf("session-b-item")) },
        )
        assertEquals(listOf("session-b-item"), otherSession.items)

        now = 1_500L
        val afterExpiry = assertIs<McpListingResult.Success<String>>(
            cache.getResult("session-a") { McpListingResult.Success(listOf("refreshed-after-ttl")) },
        )
        assertEquals(listOf("refreshed-after-ttl"), afterExpiry.items)

        val noCache = McpCatalogCache<String>(ttlMs = 10_000L, cacheScope = McpCacheScope.NONE)
        var calls = 0
        noCache.getResult("s") { McpListingResult.Success(listOf("${++calls}")) }
        noCache.getResult("s") { McpListingResult.Success(listOf("${++calls}")) }
        assertEquals(2, calls)
    }

    @Test
    fun listChangedNotificationsInvalidateCatalogsAndOverPageOrErrorsNeverPolluteCache() = runTest {
        var pageCalls = 0
        var failPage2 = true
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            val cursor = req.jsonBody()["params"]?.jsonObject?.get("cursor")?.jsonPrimitive?.content
            when (req.rpcMethod()) {
                McpMethods.TOOLS_LIST -> {
                    pageCalls++
                    if (cursor == null) {
                        jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"t1","inputSchema":{"type":"object"}}],"nextCursor":"p2"}}""")
                    } else if (failPage2) {
                        jsonEvents("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"page 2 boom"}}""")
                    } else {
                        jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"t2","inputSchema":{"type":"object"}}]}}""")
                    }
                }
                McpMethods.RESOURCES_LIST -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"resources":[{"uri":"r://1"}],"nextCursor":"c-${++pageCalls}"}}""",
                )
                else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        val catalogs = McpServerCatalogSet(ttlMs = 60_000L, cacheScope = McpCacheScope.GLOBAL)
        catalogs.attachTo(client)
        val provider = McpToolProvider(client, serverId = "srv", catalog = catalogs.tools, resourceCatalog = catalogs.resources, promptCatalog = catalogs.prompts, maxListPages = 2)

        assertFailsWith<McpListingException> { provider.listTools() }
        failPage2 = false
        assertEquals(listOf("t1", "t2"), provider.listTools().map(ToolDescriptor::name))
        val cachedCalls = pageCalls
        assertEquals(listOf("t1", "t2"), provider.listTools().map(ToolDescriptor::name))
        assertEquals(cachedCalls, pageCalls)

        catalogs.onNotification(McpServerNotification.ListChanged(McpListChangedKind.TOOLS))
        assertEquals(listOf("t1", "t2"), provider.listTools().map(ToolDescriptor::name))
        assertTrue(pageCalls > cachedCalls)

        val overPage = assertFailsWith<McpListingException> { provider.listResources() }
        assertTrue(overPage.message.contains("more than 2 pages"))
        assertNotNull(assertIs<McpListingResult.Failure>(listMcpResources(client, maxPages = 2)).problem)
    }

    @Test
    fun closingMcpToolProviderUnsubscribesNotificationListenerFromSharedClient() = runTest {
        var listCalls = 0
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when (req.rpcMethod()) {
                McpMethods.TOOLS_LIST -> {
                    listCalls++
                    jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"t-$listCalls","inputSchema":{"type":"object"}}]}}""")
                }
                else -> sseChunkEvents(
                    listOf(
                        "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\",\"params\":{}}\n\n".encodeToByteArray(),
                        "data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"content\":[]}}\n\n".encodeToByteArray(),
                    ),
                )
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        val catalog = McpToolCatalogStore(ttlMs = 60_000L, cacheScope = McpCacheScope.GLOBAL)
        val provider = McpToolProvider(client, serverId = "srv", catalog = catalog)

        assertEquals(listOf("t-1"), provider.listTools().map(ToolDescriptor::name))
        assertEquals(1, listCalls)
        val genBeforeClose = catalog.generation()

        provider.close()
        provider.close() // idempotent

        assertIs<McpCallOutcome.Complete>(client.callTool("notify_now", JsonObject(emptyMap())))
        assertEquals(genBeforeClose, catalog.generation())
        assertEquals(listOf("t-1"), provider.listTools().map(ToolDescriptor::name))
        assertEquals(1, listCalls)
    }
}
