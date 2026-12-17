package cc.noharry.agent.mcp

import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolProviderStatus
import com.sun.net.httpserver.HttpServer
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class LegacySseMcpLoopbackTest {
    private class MockSseServer(
        val server: HttpServer,
        val executor: ExecutorService,
        val getHeaders: CopyOnWriteArrayList<String>,
        val postHeaders: CopyOnWriteArrayList<String>,
        val methods: CopyOnWriteArrayList<String>,
    ) {
        val port: Int get() = server.address.port
        fun stop() { server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun legacySseConnectsListsAndCallsToolsOverRealLoopbackHttpServer() = runBlocking {
        val mock = startMockSseServer()
        val client = McpHttpClient(
            url = "http://127.0.0.1:${mock.port}/sse",
            headers = { mapOf("X-Mcp-Token" to "tok-legacy-sse") },
            clientName = "test-client",
            clientVersion = "1.0.0",
            protocolMode = McpProtocolMode.LEGACY_SSE,
            initializeTimeoutMillis = 5_000L,
            exchangeTimeoutMillis = 5_000L,
        )
        try {
            val provider = McpToolProvider(client = client, serverId = "playwright")
            assertEquals(ToolProviderStatus.CONNECTED, provider.initialize(ToolInitializeContext("s1", "r1", "req1")).status)
            assertIs<McpDialectKind.LegacySse>(client.negotiatedDialect)
            assertEquals(listOf("browser_navigate"), provider.listTools().map { it.name })

            val call = provider.callTool("browser_navigate", """{"url":"https://example.test"}""", ToolCallContext("s1", "r1", "req1"))
            assertTrue(call.success, "Expected tools/call to succeed: ${call.resultJson}")
            assertTrue(call.resultJson.contains("navigated:https://example.test"), call.resultJson)
            assertEquals(listOf("tok-legacy-sse"), mock.getHeaders.toList())
            assertTrue(mock.postHeaders.all { it == "tok-legacy-sse" })
            assertTrue("initialize?sessionId=sess-42" in mock.methods)
            assertTrue("notifications/initialized?sessionId=sess-42" in mock.methods)
            assertTrue("tools/list?sessionId=sess-42" in mock.methods)
            assertTrue("tools/call?sessionId=sess-42" in mock.methods)
        } finally {
            client.closeSession()
            mock.stop()
        }
    }

    @Test
    fun legacySseEndpointResolverRejectsCrossOriginAndResolvesRelative() {
        assertEquals(
            "http://playwright-mcp:3080/messages?sessionId=abc",
            LegacySseDialect.resolveLegacySseEndpoint("http://playwright-mcp:3080/sse", "/messages?sessionId=abc"),
        )
        assertEquals(
            "http://playwright-mcp:3080/v1/messages",
            LegacySseDialect.resolveLegacySseEndpoint("http://playwright-mcp:3080/v1/sse", "messages"),
        )
        assertFailsWith<IllegalArgumentException> {
            LegacySseDialect.resolveLegacySseEndpoint("http://playwright-mcp:3080/sse", "https://evil.example/steal")
        }
    }

    private fun startMockSseServer(): MockSseServer {
        val getHeaders = CopyOnWriteArrayList<String>()
        val postHeaders = CopyOnWriteArrayList<String>()
        val methods = CopyOnWriteArrayList<String>()
        val sseOut = AtomicReference<OutputStream?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/sse") { ex ->
            getHeaders += ex.requestHeaders.getFirst("X-Mcp-Token").orEmpty()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody
            sseOut.set(out)
            out.write("event: endpoint\ndata: /messages?sessionId=sess-42\n\n".toByteArray())
            out.flush()
            try { while (!Thread.currentThread().isInterrupted) Thread.sleep(25L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } finally { runCatching { out.close() } }
        }
        server.createContext("/messages") { ex ->
            postHeaders += ex.requestHeaders.getFirst("X-Mcp-Token").orEmpty()
            val req = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val method = req["method"]?.jsonPrimitive?.content.orEmpty()
            methods += "$method?${ex.requestURI.rawQuery.orEmpty()}"
            ex.sendResponseHeaders(202, "Accepted".length.toLong())
            ex.responseBody.use { it.write("Accepted".toByteArray()) }
            val id = req["id"]
            val out = sseOut.get()
            if (id != null && out != null) {
                synchronized(out) {
                    out.write("event: message\ndata: ${buildSseReply(method, id, req)}\n\n".toByteArray())
                    out.flush()
                }
            }
        }
        server.start()
        return MockSseServer(server, executor, getHeaders, postHeaders, methods)
    }

    private fun buildSseReply(method: String, id: JsonElement, req: JsonObject): String {
        val idJson = if (id is JsonPrimitive && id.isString) "\"${id.content}\"" else id.toString()
        return when (method) {
            McpMethods.INITIALIZE -> """{"jsonrpc":"2.0","id":$idJson,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"playwright-sse","version":"1.0"}}}"""
            McpMethods.TOOLS_LIST -> """{"jsonrpc":"2.0","id":$idJson,"result":{"tools":[{"name":"browser_navigate","description":"Navigate browser","inputSchema":{"type":"object","properties":{"url":{"type":"string"}}}}]}}"""
            McpMethods.TOOLS_CALL -> {
                val url = req["params"]?.jsonObject?.get("arguments")?.jsonObject?.get("url")?.jsonPrimitive?.content.orEmpty()
                """{"jsonrpc":"2.0","id":$idJson,"result":{"content":[{"type":"text","text":"navigated:$url"}],"isError":false}}"""
            }
            else -> """{"jsonrpc":"2.0","id":$idJson,"result":{}}"""
        }
    }
}
