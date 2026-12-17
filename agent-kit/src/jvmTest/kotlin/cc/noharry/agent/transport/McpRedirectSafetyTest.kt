package cc.noharry.agent.transport

import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpProtocolMode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRedirectSafetyTest {
    private val credentials = mapOf("Authorization" to "Bearer fixture", "x-api-key" to "fixture-key")

    @Test
    fun credentialsAndLegacySessionStayAtTheOriginalOrigin() = runBlocking {
        val forwarded = CopyOnWriteArrayList<Map<String, List<String>>>()
        val target = server { exchange ->
            forwarded += exchange.requestHeaders
            exchange.sendResponseHeaders(204, -1)
        }
        try {
            for (code in listOf(302, 307)) for (method in listOf("initialize", "server/discover", "tools/list", "tools/call", "DELETE")) {
                for (useDefault in listOf(true, false)) {
                    assertRefused(code, method, target.url(), useDefault)
                    assertTrue("Redirect target received an MCP request for $method ($code)", forwarded.isEmpty())
                }
            }
        } finally {
            target.stop(0)
        }
    }

    private suspend fun assertRefused(code: Int, method: String, target: String, useDefault: Boolean) {
        val received = CopyOnWriteArrayList<Map<String, String?>>()
        val origin = server { exchange -> respond(exchange, method, code, target, received) }
        try {
            val mode = if (method == "server/discover") McpProtocolMode.MODERN_2026 else McpProtocolMode.LEGACY_2025
            val client = if (useDefault) {
                McpHttpClient(origin.url(), { credentials }, clientName = "test", clientVersion = "1", protocolMode = mode).asMcpClient()
            } else {
                McpClient.http(origin.url(), OkHttpHttpTransport(), "test", "1", { credentials }, protocolMode = mode)
            }
            when (method) {
                "initialize" -> assertFalse(client.connect().ok)
                "DELETE" -> assertTrue(client.connect().ok)
                else -> {
                    val outcome = when (method) {
                        "server/discover" -> client.discover()
                        "tools/list" -> client.listTools()
                        else -> client.callTool("run", JsonObject(emptyMap()))
                    }
                    assertEquals(code, (outcome as McpCallOutcome.TransportFailure).statusCode)
                }
            }
            client.close()
            val headers = received.single()
            credentials.forEach { (key, value) -> assertEquals(value, headers[key]) }
            if (mode == McpProtocolMode.LEGACY_2025 && method != "initialize") assertEquals("session", headers["Mcp-Session-Id"])
        } finally {
            origin.stop(0)
        }
    }

    private fun respond(
        exchange: HttpExchange,
        redirect: String,
        code: Int,
        target: String,
        received: MutableList<Map<String, String?>>,
    ) {
        val rpc = if (exchange.requestMethod == "DELETE") null else Json.parseToJsonElement(exchange.requestBody.reader().readText()).jsonObject
        val method = rpc?.get("method")?.jsonPrimitive?.content ?: "DELETE"
        if (method == redirect) {
            received += (credentials.keys + "Mcp-Session-Id").associateWith { exchange.requestHeaders.getFirst(it) }
            exchange.responseHeaders.add("Location", target)
            exchange.sendResponseHeaders(code, -1)
        } else if (method == "initialize") {
            val id = rpc?.get("id")
            val response = """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{}}}""".toByteArray()
            exchange.responseHeaders.add("Mcp-Session-Id", "session")
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.write(response)
        } else exchange.sendResponseHeaders(202, -1)
    }

    private fun server(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { it.use(handler) }
            start()
        }

    private fun HttpServer.url() = "http://127.0.0.1:${address.port}/mcp"
}
