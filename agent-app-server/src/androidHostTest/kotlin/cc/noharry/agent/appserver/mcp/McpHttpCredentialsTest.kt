package cc.noharry.agent.appserver.mcp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.RuntimeBackend
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Loopback HTTP regressions verifying MCP credential isolation across origin rotations and session teardown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class McpHttpCredentialsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() = AppServerTesting.reset()

    @Test
    fun legacySessionCleanupNeverUsesReplacementCredentialsFromAnotherOrigin() = runBlocking {
        val originARequests = CopyOnWriteArrayList<ObservedHttpRequest>()
        val originADeleteSeen = CompletableDeferred<ObservedHttpRequest>()
        val originBRequests = CopyOnWriteArrayList<ObservedHttpRequest>()

        LegacyLoopbackServer { req, socket ->
            originARequests += req
            handleLegacyServer(req, socket, sessionId = "sess-origin-a", onDelete = { originADeleteSeen.complete(req) })
        }.use { originA ->
            LegacyLoopbackServer { req, socket ->
                originBRequests += req
                handleLegacyServer(req, socket, sessionId = "sess-origin-b")
            }.use { originB ->
                val id = establishOriginASession(originA.url("/mcp"))
                rotateToOriginBAndTriggerDelayedTeardown(id, originB.url("/mcp"))

                val deleteReq = withTimeout(5_000L) { originADeleteSeen.await() }
                assertEquals("DELETE", deleteReq.method)
                assertEquals("sess-origin-a", deleteReq.header("Mcp-Session-Id"))
                assertOriginANeverSawOriginBCredentials(originARequests)
                assertOriginBReceivesReplacementCredentials(id, originBRequests)
            }
        }
    }

    @Test
    fun validationRejectedMcpEditPreservesConnectedClientAndCatalog() = runBlocking {
        val requests = CopyOnWriteArrayList<ObservedHttpRequest>()
        val deleteSeen = CompletableDeferred<ObservedHttpRequest>()

        LegacyLoopbackServer { req, socket ->
            requests += req
            handleLegacyServer(
                req, socket, sessionId = "sess-live-1", toolsJson = PING_TOOL_JSON,
                onDelete = { deleteSeen.complete(req) },
            )
        }.use { server ->
            val url = server.url("/mcp")
            val (id, clientBefore, cachedBefore) = establishLiveServerWithCatalog(url)
            val initCountBefore = requests.count { it.rpcMethod() == "initialize" }
            val backend = RuntimeBackend(context)

            assertNotNull(backend.saveMcp(McpServerDraft(id, " ", McpServerKind.HTTP, url = url)))
            assertNotNull(backend.saveMcp(McpServerDraft(id, "Origin A", McpServerKind.HTTP, url = url, headers = "no colon")))
            assertNotNull(backend.saveMcp(McpServerDraft(id, "Origin A", McpServerKind.HTTP, url = url, headers = "Accept: x")))
            assertNotNull(RuntimeSession.saveMcpServer(context, McpServerDraft(id, "Origin A", McpServerKind.HTTP, url = "ftp://a.test/mcp")))
            assertNotNull(RuntimeSession.saveMcpServer(context, McpServerDraft(id, "Origin A", McpServerKind.HTTP, url = url, token = "bad token")))

            val liveServer = loadMcpServers(context).single { it.id == id }
            assertSame(clientBefore, McpHttpClients.get(context, liveServer))
            assertEquals(cachedBefore, McpToolCatalogs.cache(id).cachedForTest())
            assertTrue(clientBefore.sendRequest("tools/list", JsonObject(emptyMap())).ok)
            assertEquals(initCountBefore, requests.count { it.rpcMethod() == "initialize" })
            assertFalse("Validation rejections must not send DELETE", deleteSeen.isCompleted)
            assertTrue(requests.none { it.method == "DELETE" })
        }
    }

    @Test
    fun rejectedCrossOriginBlankSaveDoesNotDeleteExistingLegacySession() = runBlocking {
        val requests = CopyOnWriteArrayList<ObservedHttpRequest>()
        val deleteSeen = CompletableDeferred<ObservedHttpRequest>()

        LegacyLoopbackServer { req, socket ->
            requests += req
            handleLegacyServer(
                req, socket, sessionId = "sess-origin-a", toolsJson = PING_TOOL_JSON,
                onDelete = { deleteSeen.complete(req) },
            )
        }.use { originA ->
            val (id, clientBefore, cachedBefore) = establishLiveServerWithCatalog(originA.url("/mcp"))
            val crossOriginBlank = McpServerDraft(id, "Moved", McpServerKind.HTTP, url = "https://evil.test/mcp")

            val backendFinding = RuntimeBackend(context).saveMcp(crossOriginBlank)
            val sessionFinding = RuntimeSession.saveMcpServer(context, crossOriginBlank)
            assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, backendFinding?.code)
            assertEquals(FindingCode.MODEL_KEY_TYPE_AGAIN.name, sessionFinding?.code)

            val liveServer = loadMcpServers(context).single { it.id == id }
            assertSame(clientBefore, McpHttpClients.get(context, liveServer))
            assertEquals(cachedBefore, McpToolCatalogs.cache(id).cachedForTest())
            assertTrue(clientBefore.sendRequest("tools/list", JsonObject(emptyMap())).ok)
            delay(100L)
            assertFalse("Rejected blank cross-origin edit must not tear down Legacy 2025 session", deleteSeen.isCompleted)
            assertTrue(requests.none { it.method == "DELETE" })

            // Positive control: closing the live client sends DELETE for the preserved Legacy 2025 session.
            McpHttpClients.close(id)
            val deleteReq = withTimeout(5_000L) { deleteSeen.await() }
            assertEquals("DELETE", deleteReq.method)
            assertEquals("sess-origin-a", deleteReq.header("Mcp-Session-Id"))
        }
    }

    private suspend fun establishLiveServerWithCatalog(url: String): Triple<String, cc.noharry.agent.mcp.McpHttpClient, List<cc.noharry.agent.spi.ToolDescriptor>> {
        val draft = McpServerDraft(
            id = null,
            label = "Origin A",
            kind = McpServerKind.HTTP,
            url = url,
            token = TOKEN_A,
            headers = "X-Custom-Auth: $HEADER_A",
            query = mapOf("api_key" to QUERY_A),
        )
        assertNull(RuntimeSession.saveMcpServer(context, draft))
        val server = loadMcpServers(context).single()
        val tools = McpToolCatalogs.tools(context, server)
        assertEquals(listOf("ping"), tools.map { it.name })
        withTimeout(5_000L) {
            while (McpToolCatalogs.cache(server.id).cachedForTest() == null) delay(10L)
        }
        val cached = requireNotNull(McpToolCatalogs.cache(server.id).cachedForTest())
        return Triple(server.id, McpHttpClients.get(context, server), cached)
    }

    private suspend fun establishOriginASession(originAUrl: String): String {
        val saved = saveMcpServerDraft(
            context,
            McpServerDraft(
                id = null,
                label = "Origin A",
                kind = McpServerKind.HTTP,
                url = originAUrl,
                token = TOKEN_A,
                headers = "X-Custom-Auth: $HEADER_A\nX-Origin-A-Only: only-a",
                query = mapOf("api_key" to QUERY_A),
            ),
        ) as McpSaveResult.Saved
        val serverA = loadMcpServers(context).single { it.id == saved.id }
        val clientA = McpHttpClients.get(context, serverA)
        assertTrue(clientA.connect().ok)
        return saved.id
    }

    private fun rotateToOriginBAndTriggerDelayedTeardown(id: String, originBUrl: String) {
        val rotated = saveMcpServerDraft(
            context,
            McpServerDraft(
                id = id,
                label = "Origin B",
                kind = McpServerKind.HTTP,
                url = originBUrl,
                token = TOKEN_B,
                headers = "X-Custom-Auth: $HEADER_B\nX-Origin-B-Only: $HEADER_B_ONLY",
                query = mapOf("api_key" to QUERY_B, "b_secret" to QUERY_B_EXTRA),
            ),
        )
        assertTrue(rotated is McpSaveResult.Saved)
        assertEquals("Bearer $TOKEN_B", McpSecrets.requestHeaders(context, id)["Authorization"])
        assertEquals(mapOf("api_key" to QUERY_B, "b_secret" to QUERY_B_EXTRA), McpSecrets.requestQuery(context, id))
        // Delay retiring origin A's client until AFTER origin B's replacement credentials are fully persisted.
        McpHttpClients.close(id)
    }

    private fun assertOriginANeverSawOriginBCredentials(requests: List<ObservedHttpRequest>) {
        assertTrue(requests.any { it.method == "DELETE" })
        for (req in requests) {
            val allHeaders = req.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
            assertFalse("Origin A saw B bearer token in ${req.method} ${req.target}", allHeaders.contains(TOKEN_B))
            assertFalse("Origin A saw B custom header value in ${req.method} ${req.target}", allHeaders.contains(HEADER_B))
            assertFalse("Origin A saw B-only header in ${req.method} ${req.target}", allHeaders.contains(HEADER_B_ONLY))
            assertFalse("Origin A saw B query value in ${req.method} ${req.target}", req.target.contains(QUERY_B))
            assertFalse("Origin A saw B extra query value in ${req.method} ${req.target}", req.target.contains(QUERY_B_EXTRA))
            assertEquals("Bearer $TOKEN_A", req.header("Authorization"))
            assertEquals(HEADER_A, req.header("X-Custom-Auth"))
            assertTrue("Expected origin A query credential on ${req.method} ${req.target}", req.target.contains("api_key=$QUERY_A"))
        }
    }

    private suspend fun assertOriginBReceivesReplacementCredentials(id: String, originBRequests: List<ObservedHttpRequest>) {
        val serverB = loadMcpServers(context).single { it.id == id }
        val clientB = McpHttpClients.get(context, serverB)
        assertTrue(clientB.connect().ok)
        assertTrue(originBRequests.isNotEmpty())
        val first = originBRequests.first()
        assertEquals("Bearer $TOKEN_B", first.header("Authorization"))
        assertEquals(HEADER_B, first.header("X-Custom-Auth"))
        assertEquals(HEADER_B_ONLY, first.header("X-Origin-B-Only"))
        assertTrue(first.target.contains("api_key=$QUERY_B"))
        assertTrue(first.target.contains("b_secret=$QUERY_B_EXTRA"))
        assertFalse(first.target.contains(QUERY_A))
        McpHttpClients.close(id)
    }

    private fun handleLegacyServer(
        req: ObservedHttpRequest,
        socket: Socket,
        sessionId: String,
        toolsJson: String = "[]",
        onDelete: () -> Unit = {},
    ) {
        if (req.method == "DELETE") {
            onDelete()
            writeResponse(socket, 200, "")
            return
        }
        val rpc = Json.parseToJsonElement(req.body.decodeToString()).jsonObject
        val id = rpc["id"]?.jsonPrimitive?.int
        val method = rpc["method"]?.jsonPrimitive?.content.orEmpty()
        when (method) {
            "server/discover" -> writeResponse(socket, 404, """{"error":"legacy only"}""")
            "initialize" -> writeResponse(
                socket,
                200,
                """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"fake","version":"1.0"}}}""",
                extraHeaders = mapOf("Mcp-Session-Id" to sessionId),
            )
            "notifications/initialized" -> writeResponse(socket, 202, "")
            else -> writeResponse(socket, 200, """{"jsonrpc":"2.0","id":$id,"result":{"tools":$toolsJson}}""")
        }
    }

    private companion object {
        const val TOKEN_A = "token-origin-a"
        const val TOKEN_B = "token-origin-b"
        const val HEADER_A = "header-origin-a"
        const val HEADER_B = "header-origin-b"
        const val HEADER_B_ONLY = "header-only-b"
        const val QUERY_A = "query-origin-a"
        const val QUERY_B = "query-origin-b"
        const val QUERY_B_EXTRA = "query-extra-b"
        const val PING_TOOL_JSON = """[{"name":"ping","description":"Ping tool","inputSchema":{"type":"object"}}]"""
    }
}

private data class ObservedHttpRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun rpcMethod(): String? = runCatching {
        Json.parseToJsonElement(body.decodeToString()).jsonObject["method"]?.jsonPrimitive?.content
    }.getOrNull()
}

private class LegacyLoopbackServer(
    private val handle: (ObservedHttpRequest, Socket) -> Unit,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()

    private val acceptThread = thread(isDaemon = true, name = "mcp-creds-test-accept") {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            sockets += socket
            thread(isDaemon = true, name = "mcp-creds-test-conn") {
                runCatching {
                    socket.use { conn ->
                        val req = readHttpRequest(BufferedInputStream(conn.getInputStream())) ?: return@use
                        handle(req, conn)
                    }
                }
            }
        }
    }

    fun url(path: String): String = "http://127.0.0.1:${server.localPort}$path"

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000L)
    }
}

private fun readHttpRequest(input: BufferedInputStream): ObservedHttpRequest? {
    val requestLine = readLineCrLf(input) ?: return null
    val parts = requestLine.split(' ')
    val headers = LinkedHashMap<String, String>()
    var contentLength = 0
    while (true) {
        val line = readLineCrLf(input) ?: break
        if (line.isEmpty()) break
        val idx = line.indexOf(':')
        if (idx > 0) {
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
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
    return ObservedHttpRequest(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "/" }, headers, body)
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

private fun writeResponse(socket: Socket, status: Int, body: String, extraHeaders: Map<String, String> = emptyMap()) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val extras = extraHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
    val header = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n${extras}Connection: close\r\n\r\n"
    socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
    socket.getOutputStream().write(bytes)
    socket.getOutputStream().flush()
}
