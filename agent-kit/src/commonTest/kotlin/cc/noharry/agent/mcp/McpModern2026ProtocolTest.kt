package cc.noharry.agent.mcp

import cc.noharry.agent.mcp.auth.AuthRequiredException
import cc.noharry.agent.mcp.auth.McpAuthChallenge
import cc.noharry.agent.mcp.auth.McpAuthContext
import cc.noharry.agent.mcp.auth.McpAuthProvider
import cc.noharry.agent.mcp.auth.McpAuthRetryDecision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class McpModern2026ProtocolTest {
    @Test
    fun modern2026SendsStatelessHeadersMetaAndBlocksReservedHeaderSpoofing() = runTest {
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"ok"}]}}""")
        }
        val client = McpClient.http(
            url = "https://mcp.test/rpc",
            http = transport,
            clientName = "kmp-client",
            clientVersion = "1.0.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            headers = {
                mapOf(
                    "X-Custom-Trace" to "trace-42",
                    "MCP-Protocol-Version" to "1999-01-01",
                    "Mcp-Session-Id" to "spoofed-session",
                    "Mcp-Method" to "spoofed/method",
                    "Mcp-Name" to "spoofed_tool",
                    "Mcp-Param-Region" to "spoofed-region",
                    "Content-Type" to "text/plain",
                )
            },
        )

        val outcome = client.callTool(
            name = "get_weather",
            arguments = buildJsonObject { put("city", "Tokyo") },
            options = McpCallOptions(routingParams = mapOf("region" to "apac")),
        )

        assertIs<McpCallOutcome.Complete>(outcome)
        assertEquals(1, transport.requests.size)
        val req = transport.requests.single()
        assertEquals("2026-07-28", req.headers["MCP-Protocol-Version"])
        assertEquals("tools/call", req.headers["Mcp-Method"])
        assertEquals("get_weather", req.headers["Mcp-Name"])
        assertEquals("apac", req.headers["Mcp-Param-Region"])
        assertEquals("trace-42", req.headers["X-Custom-Trace"])
        assertNull(req.headers["Mcp-Session-Id"])
        val meta = req.jsonBody()["params"]!!.jsonObject["_meta"]!!.jsonObject
        assertEquals("2026-07-28", meta[McpMethods.META_PROTOCOL_VERSION]!!.jsonPrimitive.content)
        assertEquals("kmp-client", meta[McpMethods.META_CLIENT_INFO]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(meta.containsKey(McpMethods.META_CLIENT_CAPABILITIES))
    }

    @Test
    fun modern2026ServerDiscoverAndRoutingHeadersForResourcesAndPrompts() = runTest {
        val transport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when (req.rpcMethod()) {
                McpMethods.SERVER_DISCOVER -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2026-07-28","serverInfo":{"name":"srv","version":"2.0"},"capabilities":{"tools":{}}}}""",
                )
                McpMethods.RESOURCES_READ -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"contents":[{"uri":"file:///a.txt","text":"hi"}]}}""")
                McpMethods.PROMPTS_GET -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"messages":[]}}""")
                else -> error("Unexpected method: ${req.rpcMethod()}")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)

        val discover = assertIs<McpCallOutcome.Complete>(client.discover())
        val parsed = parseServerDiscovery(discover.result.jsonObject, McpProtocolVersions.MODERN_2026)
        assertEquals("srv", parsed.serverInfo?.name)
        assertIs<McpCallOutcome.Complete>(client.readResource("file:///a.txt"))
        assertIs<McpCallOutcome.Complete>(client.getPrompt("summarize"))

        assertEquals("server/discover", transport.requests[0].headers["Mcp-Method"])
        assertEquals("file:///a.txt", transport.requests[1].headers["Mcp-Name"])
        assertEquals("file:///a.txt", transport.requests[1].headers["Mcp-Param-Uri"])
        assertEquals("summarize", transport.requests[2].headers["Mcp-Name"])
    }

    @Test
    fun modern2026SubscriptionsListenHandlesAckReconnectAndResubscribe() = runTest {
        var attempts = 0
        val transport = RecordingStreamTransport { req ->
            attempts++
            assertEquals(McpMethods.SUBSCRIPTIONS_LISTEN, req.headers["Mcp-Method"])
            if (attempts == 1) {
                sseChunkEvents(
                    listOf(
                        "id: ev-1\nretry: 1\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/subscriptions/acknowledged\",\"params\":{\"subscriptionId\":\"sub-1\",\"channels\":[\"tools\"]}}\n\n".encodeToByteArray(),
                    ),
                )
            } else {
                assertEquals("ev-1", req.headers["Last-Event-ID"])
                sseChunkEvents(
                    listOf(
                        "id: ev-2\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\",\"params\":{}}\n\n".encodeToByteArray(),
                    ),
                )
            }
        }
        val receivedListener = mutableListOf<McpServerNotification>()
        val client = McpClient.http(
            url = "https://mcp.test/rpc",
            http = transport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            baseReconnectDelayMillis = 1L,
            maxReconnectDelayMillis = 5L,
        )
        client.addNotificationListener { receivedListener += it }

        val events = client.listenSubscriptions(McpSubscriptionRequest(channels = listOf("tools"))).take(2).toList()

        assertEquals(2, attempts)
        val ack = assertIs<McpServerNotification.SubscriptionsAcknowledged>(events[0])
        assertEquals("sub-1", ack.subscriptionId)
        val changed = assertIs<McpServerNotification.ListChanged>(events[1])
        assertEquals(McpListChangedKind.TOOLS, changed.kind)
        assertEquals(2, receivedListener.size)
    }

    @Test
    fun modern2026HandlesHttp400VersionNegotiation32022ModernAndLegacy() = runTest {
        val modernTransport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            if (req.headers["MCP-Protocol-Version"] == "2026-07-28") {
                jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"error":{"code":-32022,"message":"Unsupported version","data":{"supportedVersions":["2026-05-01","2025-11-25"]}}}""",
                    statusCode = 400,
                )
            } else {
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}""")
            }
        }
        val modernClient = McpClient.http(
            url = "https://mcp.test/rpc",
            http = modernTransport,
            clientName = "app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            supportedProtocolVersions = listOf("2026-07-28", "2026-05-01", "2025-11-25"),
        )
        assertIs<McpCallOutcome.Complete>(modernClient.listTools())
        assertEquals("2026-05-01", modernTransport.requests.last().headers["MCP-Protocol-Version"])

        val autoDowngradeTransport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when {
                req.headers["MCP-Protocol-Version"] == "2026-07-28" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"error":{"code":-32022,"message":"Legacy only","data":{"supportedVersions":["2025-06-18","2025-03-26"]}}}""",
                    statusCode = 400,
                )
                req.rpcMethod() == "initialize" -> jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18"}}""",
                    headers = mapOf("Mcp-Session-Id" to "leg-1"),
                )
                req.rpcMethod() == "notifications/initialized" -> statusEvents(202)
                else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}""")
            }
        }
        val autoClient = McpClient.http("https://mcp.test/rpc", autoDowngradeTransport, "app", "1.0")
        assertIs<McpCallOutcome.Complete>(autoClient.listTools())
        assertEquals(McpDialectKind.Legacy2025("2025-06-18"), autoClient.negotiatedDialect)
        assertEquals("leg-1", autoDowngradeTransport.requests.last().headers["Mcp-Session-Id"])
    }

    @Test
    fun modern2026HandlesHttp400Capability32021AndHeaderMismatch32020() = runTest {
        val capTransport = RecordingStreamTransport { req ->
            jsonEvents(
                """{"jsonrpc":"2.0","id":${req.rpcId()},"error":{"code":-32021,"message":"Missing elicitation capability","data":{"missingCapabilities":["elicitation"]}}}""",
                statusCode = 400,
            )
        }
        val capClient = McpClient.http("https://mcp.test/rpc", capTransport, "app", "1.0")
        val capOutcome = assertIs<McpCallOutcome.RpcFailure>(capClient.listTools())
        assertEquals(McpRpcErrorCodes.CAPABILITY_UNSATISFIED, capOutcome.code)
        assertEquals(1, capTransport.requests.size)

        var calls = 0
        val headerTransport = RecordingStreamTransport { req ->
            calls++
            val id = req.rpcId()
            if (calls == 1) {
                jsonEvents(
                    """{"jsonrpc":"2.0","id":$id,"error":{"code":-32020,"message":"Header mismatch","data":{"expectedHeaders":{"Mcp-Param-Tenant":"acme"}}}}""",
                    statusCode = 400,
                )
            } else {
                assertEquals("acme", req.headers["Mcp-Param-Tenant"])
                jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}""")
            }
        }
        val headerClient = McpClient.http("https://mcp.test/rpc", headerTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026)
        assertIs<McpCallOutcome.Complete>(headerClient.listTools())
        assertEquals(2, calls)
    }

    @Test
    fun autoModeReusesToolsListWithoutExtraProbeUsesDialectCacheAndFallsBackToLegacy() = runTest {
        val cache = McpDialectCache()
        val modernTransport = RecordingStreamTransport { req ->
            val result = if (req.rpcMethod() == McpMethods.TOOLS_CALL) """{"content":[]}""" else """{"tools":[]}"""
            jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":$result}""")
        }
        val firstClient = McpClient.http("https://modern.test/mcp", modernTransport, "app", "1.0", dialectCache = cache)
        assertIs<McpCallOutcome.Complete>(firstClient.listTools())
        assertEquals(listOf(McpMethods.TOOLS_LIST), modernTransport.requests.map { it.rpcMethod() })

        val secondClient = McpClient.http("https://modern.test/mcp", modernTransport, "app", "1.0", dialectCache = cache)
        assertIs<McpCallOutcome.Complete>(secondClient.callTool("ping", JsonObject(emptyMap())))
        assertEquals(listOf(McpMethods.TOOLS_LIST, McpMethods.TOOLS_CALL), modernTransport.requests.map { it.rpcMethod() })

        val legacyTransport = RecordingStreamTransport { req ->
            val id = req.rpcId()
            when {
                req.rpcMethod() == "initialize" -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-03-26"}}""", headers = mapOf("Mcp-Session-Id" to "s-99"))
                req.rpcMethod() == "notifications/initialized" -> statusEvents(202)
                req.headers["Mcp-Session-Id"] != "s-99" -> statusEvents(400, "Missing Mcp-Session-Id")
                else -> jsonEvents("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}""")
            }
        }
        val legacyClient = McpClient.http("https://legacy.test/mcp", legacyTransport, "app", "1.0")
        assertIs<McpCallOutcome.Complete>(legacyClient.listTools())
        assertEquals(
            listOf(McpMethods.TOOLS_LIST, McpMethods.INITIALIZE, McpMethods.NOTIFICATIONS_INITIALIZED, McpMethods.TOOLS_LIST),
            legacyTransport.requests.map { it.rpcMethod() },
        )
        assertEquals(McpDialectKind.Legacy2025("2025-03-26"), legacyClient.negotiatedDialect)
    }

    @Test
    fun authProviderAttachesBearerHandlesInsufficientScopeRetryAndAuthRequiredException() = runTest {
        var challengeSeen: McpAuthChallenge? = null
        val retryAuth = object : McpAuthProvider {
            override suspend fun authorizationHeader(context: McpAuthContext): String = "Bearer initial-token"
            override suspend fun onAuthChallenge(context: McpAuthContext, challenge: McpAuthChallenge): McpAuthRetryDecision {
                challengeSeen = challenge
                return McpAuthRetryDecision.Retry("Bearer stepped-up-token")
            }
        }
        val transport = RecordingStreamTransport { req ->
            if (req.headers["Authorization"] == "Bearer initial-token") {
                statusEvents(
                    403,
                    headers = mapOf(
                        "WWW-Authenticate" to """Bearer error="insufficient_scope", scope="tools:write", resource_metadata="https://mcp.test/.well-known/oauth-protected-resource"""",
                    ),
                )
            } else {
                jsonEvents("""{"jsonrpc":"2.0","id":${req.rpcId()},"result":{"tools":[]}}""")
            }
        }
        val client = McpClient.http("https://mcp.test/rpc", transport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026, authProvider = retryAuth)
        assertIs<McpCallOutcome.Complete>(client.listTools())
        val challenge = requireNotNull(challengeSeen)
        assertTrue(challenge.isInsufficientScope)
        assertEquals(setOf("tools:write"), challenge.requiredScopes)
        assertEquals("https://mcp.test/.well-known/oauth-protected-resource", challenge.resourceMetadataUrl)

        val interactiveAuth = object : McpAuthProvider {
            override suspend fun authorizationHeader(context: McpAuthContext): String? = null
            override suspend fun onAuthChallenge(context: McpAuthContext, challenge: McpAuthChallenge): McpAuthRetryDecision {
                throw AuthRequiredException(challenge, "Login required")
            }
        }
        val unauthTransport = RecordingStreamTransport { statusEvents(401, headers = mapOf("WWW-Authenticate" to """Bearer realm="mcp"""")) }
        val unauthClient = McpClient.http("https://mcp.test/rpc", unauthTransport, "app", "1.0", protocolMode = McpProtocolMode.MODERN_2026, authProvider = interactiveAuth)
        val thrown = assertFailsWith<AuthRequiredException> { unauthClient.listTools() }
        assertEquals(401, thrown.challenge.statusCode)
        assertEquals("mcp", thrown.challenge.realm)
    }
}
