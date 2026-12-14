package cc.noharry.agent.transport

import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpProtocolMode
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Deterministic loopback-socket regressions for strict single-attempt MCP HTTP transport reliability
 * and sequential pooled LLM model calls over [OkHttpHttpTransport].
 */
class OkHttpMcpTransportReliabilityTest {
    @Test
    fun staleHttp10DiscoveryFollowedByNonRetryableToolCallSucceedsForExecuteAndStream() = runBlocking {
        val requests = AtomicInteger(0)
        LoopbackHttpServer { req, socket ->
            val count = requests.incrementAndGet()
            writeHttp10NoCloseHeader(socket, """{"ok":true,"n":$count}""")
            // HTTP/1.0 server closes socket immediately without `Connection: close`.
            true
        }.use { server ->
            val transport = OkHttpHttpTransport()
            val strict = transport.forStrictSingleAttempt()
            val discovery = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/list"}""".toByteArray(), retryable = true)
            val toolCall = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertEquals(200, strict.execute(discovery).statusCode)
            assertEquals(200, strict.execute(toolCall).statusCode)
            assertEquals(200, streamStatus(strict, discovery))
            assertEquals(200, streamStatus(strict, toolCall))
            assertTrue("Expected at least 4 requests served", requests.get() >= 4)
        }
    }

    @Test
    fun consecutiveNonRetryableToolCallsWithClosedSocketsSucceedForExecuteAndStream() = runBlocking {
        val requests = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            val n = requests.incrementAndGet()
            writeHttp10NoCloseHeader(socket, """{"call":$n}""")
            true
        }.use { server ->
            val strict = OkHttpHttpTransport().forStrictSingleAttempt()
            val call = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertEquals("""{"call":1}""", strict.execute(call).body.decodeToString())
            assertEquals("""{"call":2}""", strict.execute(call).body.decodeToString())
            assertEquals("""{"call":3}""", streamBody(strict, call))
            assertEquals("""{"call":4}""", streamBody(strict, call))
            assertEquals(4, requests.get())
        }
    }

    @Test
    fun responseLostAfterCompletePostFailsWithStrictlyOnePostForExecuteAndStream() = runBlocking {
        val received = AtomicInteger(0)
        LoopbackHttpServer { _, _ ->
            received.incrementAndGet()
            // Close immediately after draining complete POST body with zero response bytes.
            true
        }.use { server ->
            val strict = OkHttpHttpTransport().forStrictSingleAttempt()
            val call = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertThrowsIo { strict.execute(call) }
            assertEquals(1, received.get())

            assertThrowsIo { strict.stream(call).toList() }
            assertEquals(2, received.get())
        }
    }

    @Test
    fun redirects302And307And308NeverFollowOrReplayForExecuteAndStream() = runBlocking {
        for (code in listOf(302, 307, 308)) {
            val targetHits = AtomicInteger(0)
            val originMethods = CopyOnWriteArrayList<String>()
            LoopbackHttpServer { _, socket ->
                targetHits.incrementAndGet()
                writeHttp11(socket, 200, """{"wrong":true}""", keepAlive = false)
                true
            }.use { target ->
                LoopbackHttpServer { req, socket ->
                    originMethods += req.method
                    writeRedirect(socket, code, target.url("/redirected"))
                    true
                }.use { origin ->
                    val strict = OkHttpHttpTransport().forStrictSingleAttempt()
                    val post = HttpRequest("POST", origin.url("/mcp"), JSON_HEADERS, """{"op":"mutate"}""".toByteArray(), retryable = false)

                    assertEquals(code, strict.execute(post).statusCode)
                    assertEquals(listOf("POST"), originMethods.toList())
                    assertEquals(0, targetHits.get())

                    assertEquals(code, streamStatus(strict, post))
                    assertEquals(listOf("POST", "POST"), originMethods.toList())
                    assertEquals(0, targetHits.get())
                }
            }
        }
    }

    @Test
    fun endToEndMcpHttpClientSurvivesHttp10DiscoveryAndEnforcesSingleAttemptAndNoRedirects() = runBlocking {
        val toolCallHits = AtomicInteger(0)
        val redirectTargetHits = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            redirectTargetHits.incrementAndGet()
            writeHttp11(socket, 200, """{"jsonrpc":"2.0","id":1,"result":{"content":[]}}""", keepAlive = false)
            true
        }.use { target ->
            LoopbackHttpServer { req, socket ->
                handleModernMcpRpc(req, socket, target.url("/redirected"), toolCallHits)
                true
            }.use { server ->
                val mcp = McpHttpClient(
                    url = server.url("/mcp"),
                    headers = { emptyMap() },
                    http = OkHttpHttpTransport(),
                    clientName = "test",
                    clientVersion = "1.0",
                    protocolMode = McpProtocolMode.MODERN_2026,
                ).asMcpClient()

                assertTrue(mcp.discover() is McpCallOutcome.Complete)
                assertTrue(mcp.listTools() is McpCallOutcome.Complete)
                assertTrue(mcp.callTool("write_note", buildJsonObject { put("k", "1") }) is McpCallOutcome.Complete)
                assertTrue(mcp.callTool("write_note", buildJsonObject { put("k", "2") }) is McpCallOutcome.Complete)
                assertEquals(2, toolCallHits.get())

                val lost = mcp.callTool("drop_after_body", buildJsonObject { put("k", "3") })
                assertTrue("Expected UnknownOutcome on response loss, got $lost", lost is McpCallOutcome.UnknownOutcome)
                assertEquals(3, toolCallHits.get())

                val r302 = mcp.callTool("redirect_302", buildJsonObject { put("k", "4") })
                assertTrue(r302 is McpCallOutcome.TransportFailure && r302.statusCode == 302 && !r302.retryable)
                val r307 = mcp.callTool("redirect_307", buildJsonObject { put("k", "5") })
                assertTrue(r307 is McpCallOutcome.TransportFailure && r307.statusCode == 307 && !r307.retryable)
                val r308 = mcp.callTool("redirect_308", buildJsonObject { put("k", "6") })
                assertTrue(r308 is McpCallOutcome.TransportFailure && r308.statusCode == 308 && !r308.retryable)
                assertEquals(6, toolCallHits.get())
                assertEquals(0, redirectTargetHits.get())
            }
        }
    }

    private fun handleModernMcpRpc(
        req: RawHttpRequest,
        socket: Socket,
        redirectTargetUrl: String,
        toolCallHits: AtomicInteger,
    ) {
        val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
        val id = rpc["id"]?.jsonPrimitive?.int ?: 0
        val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
        val toolName = (rpc["params"] as? JsonObject)?.get("name")?.jsonPrimitive?.content
        when {
            method == "server/discover" -> writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2026-07-28","tools":[]}}""")
            method == "tools/list" -> writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"write_note","inputSchema":{"type":"object"}}]}}""")
            method == "tools/call" && toolName == "drop_after_body" -> toolCallHits.incrementAndGet()
            method == "tools/call" && toolName == "redirect_302" -> {
                toolCallHits.incrementAndGet()
                writeRedirect(socket, 302, redirectTargetUrl)
            }
            method == "tools/call" && toolName == "redirect_307" -> {
                toolCallHits.incrementAndGet()
                writeRedirect(socket, 307, redirectTargetUrl)
            }
            method == "tools/call" && toolName == "redirect_308" -> {
                toolCallHits.incrementAndGet()
                writeRedirect(socket, 308, redirectTargetUrl)
            }
            else -> {
                val n = toolCallHits.incrementAndGet()
                writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"ok-$n"}],"isError":false}}""")
            }
        }
    }

    @Test
    fun endToEndLegacyMcpOverHttp10SurvivesInitializeNotificationsAndToolCalls() = runBlocking {
        val toolCalls = AtomicInteger(0)
        LoopbackHttpServer { req, socket ->
            val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
            val id = rpc["id"]?.jsonPrimitive?.int ?: 0
            when (rpc["method"]?.jsonPrimitive?.content) {
                "initialize" -> writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{}}}""")
                "notifications/initialized" -> writeHttp10NoCloseHeader(socket, "", status = 202)
                "tools/list" -> writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"run","inputSchema":{"type":"object"}}]}}""")
                else -> {
                    val n = toolCalls.incrementAndGet()
                    writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"legacy-$n"}],"isError":false}}""")
                }
            }
            true
        }.use { server ->
            val mcp = McpHttpClient(
                url = server.url("/mcp"),
                headers = { emptyMap() },
                http = OkHttpHttpTransport(),
                clientName = "test",
                clientVersion = "1.0",
                protocolMode = McpProtocolMode.LEGACY_2025,
            ).asMcpClient()

            assertTrue(mcp.connect().ok)
            assertTrue(mcp.listTools() is McpCallOutcome.Complete)
            assertTrue(mcp.callTool("run", buildJsonObject { put("x", 1) }) is McpCallOutcome.Complete)
            assertTrue(mcp.callTool("run", buildJsonObject { put("x", 2) }) is McpCallOutcome.Complete)
            assertEquals(2, toolCalls.get())
        }
    }

    @Test
    fun sequentialModelStylePooledRequestsStillReuseKeepAliveConnectionForExecuteAndStream() = runBlocking {
        val served = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            val n = served.incrementAndGet()
            writeHttp11(socket, 200, """{"reply":$n}""", keepAlive = true)
            false
        }.use { server ->
            val transport = OkHttpHttpTransport()
            val modelReq = HttpRequest(
                method = "POST",
                url = server.url("/v1/messages"),
                headers = JSON_HEADERS,
                body = """{"model":"test"}""".toByteArray(),
                retryable = false,
            )

            assertEquals(200, transport.execute(modelReq).statusCode)
            assertEquals(200, transport.execute(modelReq).statusCode)
            assertEquals(200, streamStatus(transport, modelReq))
            assertEquals(200, streamStatus(transport, modelReq))
            assertEquals(4, served.get())
            assertEquals("Sequential model requests should reuse one pooled keep-alive socket", 1, server.acceptedConnections.get())
        }
    }

    @Test
    fun http11IdleKeepAliveClosedAfterDiscoveryDoesNotBreakNonRetryableToolCall() = runBlocking {
        val requests = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            val n = requests.incrementAndGet()
            // Advertise HTTP/1.1 keep-alive, then close the socket after flushing (simulating proxy/server idle close).
            writeHttp11(socket, 200, """{"n":$n}""", keepAlive = true)
            true
        }.use { server ->
            val strict = OkHttpHttpTransport().forStrictSingleAttempt()
            val listReq = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/list"}""".toByteArray(), retryable = true)
            val callReq = HttpRequest("POST", server.url("/mcp"), JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertEquals(200, strict.execute(listReq).statusCode)
            assertEquals(200, strict.execute(callReq).statusCode)
            assertEquals(200, streamStatus(strict, listReq))
            assertEquals(200, streamStatus(strict, callReq))
            assertTrue(requests.get() >= 4)
        }
    }

    @Test
    fun sharedTransportInstanceIsolatesMcpCallsWhileKeepingModelRequestsPooled() = runBlocking {
        val modelServed = AtomicInteger(0)
        val mcpCalls = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            val n = modelServed.incrementAndGet()
            writeHttp11(socket, 200, """{"model_reply":$n}""", keepAlive = true)
            false
        }.use { modelServer ->
            LoopbackHttpServer { req, socket ->
                val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
                val id = rpc["id"]?.jsonPrimitive?.int ?: 0
                val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
                if (method == "tools/call") mcpCalls.incrementAndGet()
                val result = if (method == "tools/list") """{"tools":[]}""" else """{"content":[{"type":"text","text":"ok"}],"isError":false}"""
                writeHttp10NoCloseHeader(socket, """{"jsonrpc":"2.0","id":$id,"result":$result}""")
                true
            }.use { mcpServer ->
                val shared = OkHttpHttpTransport()
                val mcp = McpHttpClient(mcpServer.url("/mcp"), { emptyMap() }, shared, "bench", "1.0", protocolMode = McpProtocolMode.MODERN_2026).asMcpClient()
                val modelReq = HttpRequest("POST", modelServer.url("/v1/chat/completions"), JSON_HEADERS, """{"messages":[]}""".toByteArray())

                assertEquals(200, shared.execute(modelReq).statusCode)
                assertTrue(mcp.listTools() is McpCallOutcome.Complete)
                assertTrue(mcp.callTool("write_note", buildJsonObject { put("k", "v") }) is McpCallOutcome.Complete)
                assertEquals(200, shared.execute(modelReq).statusCode)
                assertEquals(2, modelServed.get())
                assertEquals(1, modelServer.acceptedConnections.get())
                assertEquals(1, mcpCalls.get())
            }
        }
    }

    @Test
    fun decoratedOkHttpTransportStillIsolatesMcpHeadersWhileKeepingModelCallsPooled() = runBlocking {
        val mcpHits = AtomicInteger(0)
        LoopbackHttpServer { _, socket ->
            mcpHits.incrementAndGet()
            writeHttp10NoCloseHeader(socket, """{"ok":true}""")
            true
        }.use { mcpServer ->
            val base = OkHttpHttpTransport()
            val decorated = object : HttpTransport {
                override val supportsStreaming: Boolean = base.supportsStreaming
                override fun stream(request: HttpRequest) = base.stream(request)
                override suspend fun execute(request: HttpRequest) = base.execute(request)
            }
            val discovery = HttpRequest("POST", mcpServer.url("/mcp"), MCP_HEADERS, """{"method":"tools/list"}""".toByteArray(), retryable = true)
            val toolCall = HttpRequest("POST", mcpServer.url("/mcp"), MCP_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertEquals(200, decorated.execute(discovery).statusCode)
            assertEquals(200, decorated.execute(toolCall).statusCode)
            assertEquals(200, streamStatus(decorated, toolCall))
            assertTrue(mcpHits.get() >= 3)
        }
    }

    private suspend fun streamStatus(transport: HttpTransport, request: HttpRequest): Int =
        transport.stream(request).toList().filterIsInstance<HttpEvent.Response>().single().statusCode

    private suspend fun streamBody(transport: HttpTransport, request: HttpRequest): String =
        transport.stream(request).toList().filterIsInstance<HttpEvent.Data>()
            .fold(ByteArrayOutputStream()) { acc, data -> acc.apply { write(data.bytes) } }
            .toByteArray()
            .decodeToString()

    private suspend fun assertThrowsIo(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }
}

private data class RawHttpRequest(val method: String, val path: String, val body: ByteArray)

/** Loopback raw-socket HTTP server; [handle] returns true to close the socket after the response, false to keep alive. */
private class LoopbackHttpServer(
    private val handle: (RawHttpRequest, Socket) -> Boolean,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val acceptedConnections = AtomicInteger(0)

    private val acceptThread = thread(isDaemon = true, name = "okhttp-test-accept") {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            sockets += socket
            acceptedConnections.incrementAndGet()
            thread(isDaemon = true, name = "okhttp-test-conn") { serveConnection(socket) }
        }
    }

    fun url(path: String): String = "http://127.0.0.1:${server.localPort}$path"

    private fun serveConnection(socket: Socket) {
        runCatching {
            socket.use { conn ->
                val input = BufferedInputStream(conn.getInputStream())
                while (!server.isClosed && !conn.isClosed) {
                    val req = readRawHttpRequest(input) ?: break
                    val shouldClose = handle(req, conn)
                    if (shouldClose) break
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000L)
    }
}

private fun readRawHttpRequest(input: BufferedInputStream): RawHttpRequest? {
    val requestLine = readLineCrLf(input) ?: return null
    val parts = requestLine.split(' ')
    var contentLength = 0
    while (true) {
        val header = readLineCrLf(input) ?: break
        if (header.isEmpty()) break
        if (header.startsWith("Content-Length:", ignoreCase = true)) {
            contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
        }
    }
    val body = ByteArray(contentLength)
    var offset = 0
    while (offset < contentLength) {
        val read = input.read(body, offset, contentLength - offset)
        if (read < 0) break
        offset += read
    }
    return RawHttpRequest(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "/" }, body)
}

private fun readLineCrLf(input: BufferedInputStream): String? {
    val out = ByteArrayOutputStream()
    var prev = -1
    var sawAny = false
    while (true) {
        val b = input.read()
        if (b < 0) return if (sawAny) out.toString("UTF-8") else null
        sawAny = true
        if (b == '\n'.code) {
            val bytes = out.toByteArray()
            val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
            return String(bytes, 0, len, Charsets.UTF_8)
        }
        out.write(b)
        prev = b
    }
}

private fun writeHttp10NoCloseHeader(socket: Socket, body: String, status: Int = 200) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val header = "HTTP/1.0 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n"
    socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
    socket.getOutputStream().write(bytes)
    socket.getOutputStream().flush()
}

private fun writeHttp11(socket: Socket, status: Int, body: String, keepAlive: Boolean) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val connHeader = if (keepAlive) "keep-alive" else "close"
    val header = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: $connHeader\r\n\r\n"
    socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
    socket.getOutputStream().write(bytes)
    socket.getOutputStream().flush()
}

private fun writeRedirect(socket: Socket, code: Int, location: String) {
    val header = "HTTP/1.1 $code Redirect\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
    socket.getOutputStream().flush()
}

private val JSON_HEADERS = mapOf("Content-Type" to "application/json")
private val MCP_HEADERS = mapOf(
    "Content-Type" to "application/json",
    "MCP-Protocol-Version" to "2026-07-28",
    "Mcp-Method" to "tools/call",
)
