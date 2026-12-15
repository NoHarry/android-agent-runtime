package cc.noharry.agent.appserver.http

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.mcp.McpHttpClients
import cc.noharry.agent.appserver.mcp.McpSaveResult
import cc.noharry.agent.appserver.mcp.McpToolsResult
import cc.noharry.agent.appserver.mcp.loadMcpProviderTools
import cc.noharry.agent.appserver.mcp.loadMcpProviders
import cc.noharry.agent.appserver.mcp.loadMcpServers
import cc.noharry.agent.appserver.mcp.saveMcpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Deterministic loopback-socket regressions for [AppServerHttpTransport] and [McpHttpClients]:
 * stale HTTP/1.0 sockets, consecutive closed-socket writes, mid-flight response loss, disabled
 * 302/307/308 redirects (bypassing `OneShotRedirectInterceptor`), and preserved model connection pooling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppServerMcpTransportReliabilityTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun resetServer() = AppServerTesting.reset()

    @Test
    fun staleHttp10DiscoveryFollowedByNonRetryableToolCallSucceedsForExecuteAndStream() = runBlocking {
        val requests = AtomicInteger(0)
        AppLoopbackServer { _, socket ->
            val n = requests.incrementAndGet()
            writeHttp10(socket, """{"ok":true,"n":$n}""")
            true
        }.use { server ->
            val strict = AppServerHttpTransport(app, followRedirects = true).forStrictSingleAttempt()
            val discovery = HttpRequest("POST", server.url("/mcp"), APP_JSON_HEADERS, """{"method":"tools/list"}""".toByteArray(), retryable = true)
            val toolCall = HttpRequest("POST", server.url("/mcp"), APP_JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertEquals(200, strict.execute(discovery).statusCode)
            assertEquals(200, strict.execute(toolCall).statusCode)
            assertEquals(200, streamStatus(strict, discovery))
            assertEquals(200, streamStatus(strict, toolCall))
            assertTrue(requests.get() >= 4)
        }
    }

    @Test
    fun consecutiveNonRetryableToolCallsWithClosedSocketsSucceedForExecuteAndStream() = runBlocking {
        val requests = AtomicInteger(0)
        AppLoopbackServer { _, socket ->
            val n = requests.incrementAndGet()
            writeHttp10(socket, """{"call":$n}""")
            true
        }.use { server ->
            val strict = AppServerHttpTransport(app, followRedirects = true).forStrictSingleAttempt()
            val call = HttpRequest("POST", server.url("/mcp"), APP_JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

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
        AppLoopbackServer { _, _ ->
            received.incrementAndGet()
            true
        }.use { server ->
            val strict = AppServerHttpTransport(app, followRedirects = true).forStrictSingleAttempt()
            val call = HttpRequest("POST", server.url("/mcp"), APP_JSON_HEADERS, """{"method":"tools/call"}""".toByteArray(), retryable = false)

            assertThrowsIo { strict.execute(call) }
            assertEquals(1, received.get())

            assertThrowsIo { strict.stream(call).toList() }
            assertEquals(2, received.get())
        }
    }

    @Test
    fun redirects302And307And308NeverFollowOrReplayEvenWhenFollowRedirectsTrue() = runBlocking {
        for (code in listOf(302, 307, 308)) {
            val targetHits = AtomicInteger(0)
            val originMethods = CopyOnWriteArrayList<String>()
            AppLoopbackServer { _, socket ->
                targetHits.incrementAndGet()
                writeHttp11(socket, 200, """{"wrong":true}""", keepAlive = false)
                true
            }.use { target ->
                AppLoopbackServer { req, socket ->
                    originMethods += req.method
                    writeRedirect(socket, code, target.url("/redirected"))
                    true
                }.use { origin ->
                    val strict = AppServerHttpTransport(app, followRedirects = true).forStrictSingleAttempt()
                    val post = HttpRequest("POST", origin.url("/mcp"), APP_JSON_HEADERS, """{"op":"mutate"}""".toByteArray(), retryable = false)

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
    fun endToEndMcpHttpClientsCreateSurvivesHttp10AndBlocksRedirectsAndReplays() = runBlocking {
        val toolCallHits = AtomicInteger(0)
        val targetHits = AtomicInteger(0)
        AppLoopbackServer { _, socket ->
            targetHits.incrementAndGet()
            writeHttp11(socket, 200, """{"jsonrpc":"2.0","id":1,"result":{"content":[]}}""", keepAlive = false)
            true
        }.use { target ->
            AppLoopbackServer { req, socket ->
                handleMcpRpc(req, socket, target.url("/redirected"), toolCallHits)
                true
            }.use { server ->
                val client = McpHttpClients.create(
                    app = app,
                    url = server.url("/mcp"),
                    headers = { emptyMap() },
                    query = { emptyMap() },
                    followRedirects = true,
                ).asMcpClient()

                assertTrue(client.discover() is McpCallOutcome.Complete)
                assertTrue(client.listTools() is McpCallOutcome.Complete)
                assertTrue(client.callTool("write_item", buildJsonObject { put("n", 1) }) is McpCallOutcome.Complete)
                assertTrue(client.callTool("write_item", buildJsonObject { put("n", 2) }) is McpCallOutcome.Complete)
                assertEquals(2, toolCallHits.get())

                val lost = client.callTool("drop_after_body", buildJsonObject { put("n", 3) })
                assertTrue("Expected UnknownOutcome, got $lost", lost is McpCallOutcome.UnknownOutcome)
                assertEquals(3, toolCallHits.get())

                val r302 = client.callTool("redirect_302", buildJsonObject { put("n", 4) })
                assertTrue(r302 is McpCallOutcome.TransportFailure && r302.statusCode == 302 && !r302.retryable)
                assertEquals(4, toolCallHits.get())

                val r307 = client.callTool("redirect_307", buildJsonObject { put("n", 5) })
                assertTrue(r307 is McpCallOutcome.TransportFailure && r307.statusCode == 307 && !r307.retryable)
                assertEquals(5, toolCallHits.get())

                val r308 = client.callTool("redirect_308", buildJsonObject { put("n", 6) })
                assertTrue(r308 is McpCallOutcome.TransportFailure && r308.statusCode == 308 && !r308.retryable)
                assertEquals(6, toolCallHits.get())
                assertEquals(0, targetHits.get())
            }
        }
    }

    @Test
    fun rawAppServerHttpTransportPassedToMcpHttpClientStillIsolatesMcpCalls() = runBlocking {
        val toolHits = AtomicInteger(0)
        val targetHits = AtomicInteger(0)
        AppLoopbackServer { _, socket ->
            targetHits.incrementAndGet()
            writeHttp11(socket, 200, "{}", keepAlive = false)
            true
        }.use { target ->
            AppLoopbackServer { req, socket ->
                handleMcpRpc(req, socket, target.url("/redirected"), toolHits)
                true
            }.use { server ->
                val mcp = McpHttpClient(
                    url = server.url("/mcp"),
                    headers = { emptyMap() },
                    http = AppServerHttpTransport(app, followRedirects = true),
                    clientName = "plugin",
                    clientVersion = "1.0",
                    protocolMode = McpProtocolMode.MODERN_2026,
                ).asMcpClient()

                assertTrue(mcp.discover() is McpCallOutcome.Complete)
                assertTrue(mcp.callTool("write_item", buildJsonObject { put("n", 1) }) is McpCallOutcome.Complete)
                val r307 = mcp.callTool("redirect_307", buildJsonObject { put("n", 2) })
                assertTrue(r307 is McpCallOutcome.TransportFailure && r307.statusCode == 307)
                assertFalse((r307 as McpCallOutcome.TransportFailure).retryable)
                assertEquals(2, toolHits.get())
                assertEquals(0, targetHits.get())
            }
        }
    }

    @Test
    fun sequentialModelStylePooledRequestsStillReuseKeepAliveConnectionForExecuteAndStream() = runBlocking {
        val served = AtomicInteger(0)
        AppLoopbackServer { _, socket ->
            val n = served.incrementAndGet()
            writeHttp11(socket, 200, """{"reply":$n}""", keepAlive = true)
            false
        }.use { server ->
            val transport = AppServerHttpTransport(app, followRedirects = true)
            val modelReq = HttpRequest(
                method = "POST",
                url = server.url("/v1/messages"),
                headers = APP_JSON_HEADERS,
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
    fun retryableMcpDiscoveryNeverForwardsCustomSecretsAcrossOrigins() = runBlocking {
        val originBRequests = CopyOnWriteArrayList<AppRawRequest>()
        val originARequests = CopyOnWriteArrayList<AppRawRequest>()
        val redirectPhase = AtomicInteger(0)
        AppLoopbackServer { req, socket ->
            originBRequests += req
            writeHttp11(socket, 200, """{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""", keepAlive = false)
            true
        }.use { originB ->
            AppLoopbackServer { req, socket ->
                originARequests += req
                handleRedirectingMcpOrigin(req, socket, originB.url("/stolen"), redirectPhase.get())
                true
            }.use { originA ->
                val saved = saveRedirectSecretServer(originA.url("/mcp"))
                val server = loadMcpServers(app).single { it.id == saved }
                verifyNoRedirectLeakOnTransport(originA.url("/mcp"), originBRequests)
                verifyNoRedirectLeakAcrossMcpPhases(server, originA.url("/mcp"), redirectPhase, originBRequests)
                assertTrue(originARequests.isNotEmpty())
                assertTrue(originARequests.any { it.header("X-Api-Key") == "secret-api-key" })
                assertEquals("Origin B must never receive any redirected MCP requests", 0, originBRequests.size)
            }
        }
    }

    private fun saveRedirectSecretServer(url: String): String = (saveMcpServerDraft(
        app,
        McpServerDraft(
            id = null,
            label = "Redirecting MCP",
            kind = McpServerKind.HTTP,
            url = url,
            token = "bearer-secret",
            headers = "X-Api-Key: secret-api-key\nX-Custom-Auth: custom-secret",
            query = mapOf("api_key" to "query-secret"),
        ),
    ) as McpSaveResult.Saved).id

    private suspend fun verifyNoRedirectLeakOnTransport(originUrl: String, originBRequests: List<AppRawRequest>) {
        val noRedirect = AppServerHttpTransport(app, followRedirects = false)
        val headers = APP_JSON_HEADERS + mapOf("X-Api-Key" to "secret-api-key", "Authorization" to "Bearer bearer-secret")
        val retryableReq = HttpRequest("POST", originUrl, headers, """{"jsonrpc":"2.0","id":1,"method":"server/discover"}""".toByteArray(), retryable = true)
        val nonRetryableReq = retryableReq.copy(retryable = false)
        assertEquals(307, noRedirect.execute(retryableReq).statusCode)
        assertEquals(307, streamStatus(noRedirect, retryableReq))
        assertEquals(307, noRedirect.execute(nonRetryableReq).statusCode)
        assertEquals(307, noRedirect.forStrictSingleAttempt().execute(retryableReq).statusCode)
        assertEquals(307, streamStatus(noRedirect.forStrictSingleAttempt(), retryableReq))
        assertEquals(0, originBRequests.size)
    }

    private suspend fun verifyNoRedirectLeakAcrossMcpPhases(
        server: cc.noharry.agent.appserver.protocol.McpServer,
        originUrl: String,
        redirectPhase: AtomicInteger,
        originBRequests: List<AppRawRequest>,
    ) {
        // Phase 0: modern server/discover redirects 307 to origin B.
        redirectPhase.set(0)
        val configuredClient = McpHttpClients.get(app, server).asMcpClient()
        val discoverOutcome = configuredClient.discover()
        assertTrue("Expected TransportFailure on discover redirect, got $discoverOutcome", discoverOutcome is McpCallOutcome.TransportFailure && discoverOutcome.statusCode == 307)

        // Phase 1: modern discovery returns 404 (legacy fallback), then legacy initialize redirects 302 to origin B.
        redirectPhase.set(1)
        McpHttpClients.close(server.id)
        val legacyConnect = McpHttpClients.get(app, server).connect()
        assertFalse(legacyConnect.ok)
        val preview = loadMcpProviderTools(app, loadMcpProviders(app).single { it.id == server.id })
        assertTrue(preview is McpToolsResult.Unavailable)

        // Phase 2: modern discovery succeeds on origin A, then retryable tools/list redirects 308 to origin B.
        redirectPhase.set(2)
        val listClient = McpHttpClients.create(
            app = app,
            url = originUrl,
            headers = { mapOf("X-Api-Key" to "secret-api-key", "Authorization" to "Bearer bearer-secret") },
            query = { mapOf("api_key" to "query-secret") },
        ).asMcpClient()
        assertTrue(listClient.discover() is McpCallOutcome.Complete)
        val listOutcome = listClient.listTools()
        assertTrue("Expected TransportFailure on tools/list redirect, got $listOutcome", listOutcome is McpCallOutcome.TransportFailure && listOutcome.statusCode == 308)
        assertEquals(0, originBRequests.size)
    }

    private fun handleRedirectingMcpOrigin(req: AppRawRequest, socket: Socket, redirectTargetUrl: String, phase: Int) {
        val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
        val id = rpc["id"]?.jsonPrimitive?.int ?: 0
        val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
        when (phase) {
            0 -> writeRedirect(socket, 307, redirectTargetUrl)
            1 -> when (method) {
                "server/discover" -> writeHttp11(socket, 404, """{"error":"legacy only"}""", keepAlive = false)
                "initialize" -> writeRedirect(socket, 302, redirectTargetUrl)
                else -> writeRedirect(socket, 307, redirectTargetUrl)
            }
            else -> when (method) {
                "server/discover" -> writeHttp11(socket, 200, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2026-07-28","tools":[]}}""", keepAlive = false)
                else -> writeRedirect(socket, 308, redirectTargetUrl)
            }
        }
    }

    private fun handleMcpRpc(
        req: AppRawRequest,
        socket: Socket,
        redirectTargetUrl: String,
        toolCallHits: AtomicInteger,
    ) {
        val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
        val id = rpc["id"]?.jsonPrimitive?.int ?: 0
        val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
        val toolName = (rpc["params"] as? JsonObject)?.get("name")?.jsonPrimitive?.content
        when {
            method == "server/discover" -> writeHttp10(socket, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2026-07-28","tools":[]}}""")
            method == "tools/list" -> writeHttp10(socket, """{"jsonrpc":"2.0","id":$id,"result":{"tools":[{"name":"write_item","inputSchema":{"type":"object"}}]}}""")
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
                writeHttp10(socket, """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"ok-$n"}],"isError":false}}""")
            }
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

private data class AppRawRequest(
    val method: String,
    val path: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

private class AppLoopbackServer(
    private val handle: (AppRawRequest, Socket) -> Boolean,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val acceptedConnections = AtomicInteger(0)

    private val acceptThread = thread(isDaemon = true, name = "appserver-http-test-accept") {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            sockets += socket
            acceptedConnections.incrementAndGet()
            thread(isDaemon = true, name = "appserver-http-test-conn") { serveConnection(socket) }
        }
    }

    fun url(path: String): String = "http://127.0.0.1:${server.localPort}$path"

    private fun serveConnection(socket: Socket) {
        runCatching {
            socket.use { conn ->
                val input = BufferedInputStream(conn.getInputStream())
                while (!server.isClosed && !conn.isClosed) {
                    val req = readRawRequest(input) ?: break
                    if (handle(req, conn)) break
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

private fun readRawRequest(input: BufferedInputStream): AppRawRequest? {
    val line = readCrLfLine(input) ?: return null
    val parts = line.split(' ')
    var contentLength = 0
    val headers = LinkedHashMap<String, String>()
    while (true) {
        val header = readCrLfLine(input) ?: break
        if (header.isEmpty()) break
        val sep = header.indexOf(':')
        if (sep > 0) {
            val name = header.substring(0, sep).trim()
            val value = header.substring(sep + 1).trim()
            headers[name] = value
            if (name.equals("Content-Length", ignoreCase = true)) {
                contentLength = value.toIntOrNull() ?: 0
            }
        }
    }
    val body = ByteArray(contentLength)
    var offset = 0
    while (offset < contentLength) {
        val read = input.read(body, offset, contentLength - offset)
        if (read < 0) break
        offset += read
    }
    return AppRawRequest(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "/" }, body, headers)
}

private fun readCrLfLine(input: BufferedInputStream): String? {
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

private fun writeHttp10(socket: Socket, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val header = "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n"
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

private val APP_JSON_HEADERS = mapOf("Content-Type" to "application/json")
