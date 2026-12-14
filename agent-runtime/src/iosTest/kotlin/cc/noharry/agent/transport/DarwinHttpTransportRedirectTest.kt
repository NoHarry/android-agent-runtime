package cc.noharry.agent.transport

import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_t
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

@OptIn(ExperimentalForeignApi::class)
class DarwinHttpTransportRedirectTest {
    @Test
    fun strictViewAndRedirectPolicyMatchTransportContract() {
        val base = DarwinHttpTransport()
        val strict = base.forStrictSingleAttempt()
        assertTrue(strict !== base)
        assertTrue(strict.supportsStreaming)
        assertSame(strict, strict.forStrictSingleAttempt())

        val custom = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = emptyFlow()
            override suspend fun execute(request: HttpRequest): HttpResponse = HttpResponse(200)
        }
        assertSame(custom, custom.forStrictSingleAttempt())

        val nonRetryable = HttpRequest("POST", "https://example.test/mcp", JSON_HEADERS, retryable = false)
        val retryable = nonRetryable.copy(retryable = true)
        val mcpVersion = nonRetryable.copy(headers = mapOf("mcp-protocol-version" to "2026-07-28"))
        val mcpMethod = nonRetryable.copy(headers = mapOf("Mcp-Method" to "tools/call"))

        assertTrue(shouldDisableDarwinRedirects(nonRetryable, strictSingleAttempt = true))
        assertFalse(shouldDisableDarwinRedirects(retryable, strictSingleAttempt = true))
        assertFalse(shouldDisableDarwinRedirects(nonRetryable, strictSingleAttempt = false))
        assertTrue(shouldDisableDarwinRedirects(mcpVersion, strictSingleAttempt = false))
        assertTrue(shouldDisableDarwinRedirects(mcpMethod, strictSingleAttempt = false))
        assertFalse(shouldDisableDarwinRedirects(mcpVersion.copy(retryable = true), strictSingleAttempt = false))
    }

    @Test
    fun strictNonRetryablePostRefuses302And307And308ForExecuteAndStream() = runBlocking(Dispatchers.Default) {
        val strict = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
            .forStrictSingleAttempt()
        for (code in listOf(302, 307, 308)) {
            assertRedirectRefused(
                transport = strict,
                statusCode = code,
                headers = JSON_HEADERS,
            )
        }
    }

    @Test
    fun strictNonRetryablePostRefusesSameOriginRedirectWithoutReplay() = runBlocking(Dispatchers.Default) {
        lateinit var origin: RedirectLoopbackServer
        origin = RedirectLoopbackServer.start { req, clientFd ->
            if (req.path == "/mcp") {
                writeRedirectResponse(clientFd, 307, origin.url("/replayed"))
            } else {
                writeOkJsonResponse(clientFd, """{"replayed":true}""")
            }
        }
        try {
            val strict = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
                .forStrictSingleAttempt()
            val post = HttpRequest(
                method = "POST",
                url = origin.url("/mcp"),
                headers = JSON_HEADERS,
                body = MUTATE_BODY.encodeToByteArray(),
                retryable = false,
            )
            val execResp = withTimeout(10_000L) { strict.execute(post) }
            assertEquals(307, execResp.statusCode)
            assertEquals(listOf("/mcp"), origin.capturedRequests().map { it.path })

            val (streamCode, _) = withTimeout(10_000L) { streamStatusAndBody(strict, post) }
            assertEquals(307, streamCode)
            assertEquals(listOf("/mcp", "/mcp"), origin.capturedRequests().map { it.path })
        } finally {
            origin.close()
        }
    }

    @Test
    fun nonStrictNonMcpPostStillFollows302RedirectForExecuteAndStream() = runBlocking(Dispatchers.Default) {
        val target = RedirectLoopbackServer.start { _, clientFd ->
            writeOkJsonResponse(clientFd, """{"followed":"302"}""")
        }
        val origin = RedirectLoopbackServer.start { _, clientFd ->
            writeRedirectResponse(clientFd, 302, target.url("/redirected"))
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
            val post = HttpRequest(
                method = "POST",
                url = origin.url("/v1/messages"),
                headers = JSON_HEADERS,
                body = """{"model":"test"}""".encodeToByteArray(),
                retryable = false,
            )
            val execResp = withTimeout(10_000L) { transport.execute(post) }
            assertEquals(200, execResp.statusCode)
            assertEquals("""{"followed":"302"}""", execResp.body.decodeToString())
            assertEquals(1, origin.capturedRequests().size)
            assertEquals(listOf("GET"), target.capturedRequests().map { it.method })

            val (streamCode, streamBody) = withTimeout(10_000L) { streamStatusAndBody(transport, post) }
            assertEquals(200, streamCode)
            assertEquals("""{"followed":"302"}""", streamBody)
            assertEquals(2, origin.capturedRequests().size)
            assertEquals(listOf("GET", "GET"), target.capturedRequests().map { it.method })
        } finally {
            origin.close()
            target.close()
        }
    }

    @Test
    fun strictRetryablePostStillFollows307RedirectForExecuteAndStream() = runBlocking(Dispatchers.Default) {
        val target = RedirectLoopbackServer.start { _, clientFd ->
            writeOkJsonResponse(clientFd, """{"followed":"307"}""")
        }
        val origin = RedirectLoopbackServer.start { _, clientFd ->
            writeRedirectResponse(clientFd, 307, target.url("/redirected"))
        }
        try {
            val strict = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
                .forStrictSingleAttempt()
            val discovery = HttpRequest(
                method = "POST",
                url = origin.url("/mcp"),
                headers = MCP_VERSION_HEADERS,
                body = DISCOVERY_BODY.encodeToByteArray(),
                retryable = true,
            )
            val execResp = withTimeout(10_000L) { strict.execute(discovery) }
            assertEquals(200, execResp.statusCode)
            assertEquals("""{"followed":"307"}""", execResp.body.decodeToString())
            assertEquals(listOf(DISCOVERY_BODY), target.capturedRequests().map { it.body })

            val (streamCode, streamBody) = withTimeout(10_000L) { streamStatusAndBody(strict, discovery) }
            assertEquals(200, streamCode)
            assertEquals("""{"followed":"307"}""", streamBody)
            assertEquals(2, origin.capturedRequests().size)
            assertEquals(listOf("POST", "POST"), target.capturedRequests().map { it.method })
        } finally {
            origin.close()
            target.close()
        }
    }

    @Test
    fun directTransportWithMcpHeadersRefusesRedirectsOnlyWhenNonRetryable() = runBlocking(Dispatchers.Default) {
        val direct = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
        for (code in listOf(302, 307, 308)) {
            assertRedirectRefused(
                transport = direct,
                statusCode = code,
                headers = MCP_VERSION_HEADERS,
            )
        }
        assertRedirectRefused(
            transport = direct,
            statusCode = 307,
            headers = mapOf("Content-Type" to "application/json", "Mcp-Method" to "tools/call"),
        )

        val target = RedirectLoopbackServer.start { _, clientFd ->
            writeOkJsonResponse(clientFd, """{"discovered":true}""")
        }
        val origin = RedirectLoopbackServer.start { _, clientFd ->
            writeRedirectResponse(clientFd, 307, target.url("/redirected"))
        }
        try {
            val retryableMcp = HttpRequest(
                method = "POST",
                url = origin.url("/mcp"),
                headers = MCP_VERSION_HEADERS,
                body = DISCOVERY_BODY.encodeToByteArray(),
                retryable = true,
            )
            val resp = withTimeout(10_000L) { direct.execute(retryableMcp) }
            assertEquals(200, resp.statusCode)
            assertEquals(1, target.capturedRequests().size)
        } finally {
            origin.close()
            target.close()
        }
    }

    private suspend fun assertRedirectRefused(
        transport: HttpTransport,
        statusCode: Int,
        headers: Map<String, String>,
    ) {
        val target = RedirectLoopbackServer.start { _, clientFd ->
            writeOkJsonResponse(clientFd, """{"wrong":true}""")
        }
        val origin = RedirectLoopbackServer.start { _, clientFd ->
            writeRedirectResponse(clientFd, statusCode, target.url("/redirected"))
        }
        try {
            val post = HttpRequest(
                method = "POST",
                url = origin.url("/mcp"),
                headers = headers,
                body = MUTATE_BODY.encodeToByteArray(),
                retryable = false,
            )
            val execResp = withTimeout(10_000L) { transport.execute(post) }
            assertEquals(statusCode, execResp.statusCode)
            val location = execResp.headers.entries
                .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                ?.value
                ?.firstOrNull()
            assertEquals(target.url("/redirected"), location)
            val afterExec = origin.capturedRequests()
            assertEquals(1, afterExec.size)
            assertEquals("POST", afterExec[0].method)
            assertEquals(MUTATE_BODY, afterExec[0].body)
            assertTrue(target.capturedRequests().isEmpty(), "Expected zero redirect target hits on execute($statusCode)")

            val (streamCode, _) = withTimeout(10_000L) { streamStatusAndBody(transport, post) }
            assertEquals(statusCode, streamCode)
            assertEquals(listOf("POST", "POST"), origin.capturedRequests().map { it.method })
            assertTrue(target.capturedRequests().isEmpty(), "Expected zero redirect target hits on stream($statusCode)")
        } finally {
            origin.close()
            target.close()
        }
    }

    private suspend fun streamStatusAndBody(transport: HttpTransport, request: HttpRequest): Pair<Int, String> {
        val events = transport.stream(request).toList()
        val response = events.firstOrNull() as? HttpEvent.Response
        assertNotNull(response, "Expected initial HttpEvent.Response")
        assertEquals(HttpEvent.Done, events.lastOrNull())
        val body = events.filterIsInstance<HttpEvent.Data>()
            .joinToString("") { it.bytes.decodeToString() }
        return response.statusCode to body
    }
}

private data class CapturedHttpRequest(
    val method: String,
    val path: String,
    val body: String,
)

@OptIn(ExperimentalForeignApi::class)
private class RedirectLoopbackServer private constructor(
    val port: Int,
    private val markStopped: () -> Unit,
    private val doneSemaphore: dispatch_semaphore_t,
    private val requestsLock: PlatformReentrantLock,
    private val recorded: MutableList<CapturedHttpRequest>,
) : AutoCloseable {
    fun url(path: String): String = "http://127.0.0.1:$port$path"

    fun capturedRequests(): List<CapturedHttpRequest> = requestsLock.withLock { recorded.toList() }

    override fun close() {
        markStopped()
        dispatch_semaphore_wait(doneSemaphore, dispatch_time(0uL, 3_000_000_000L))
    }

    companion object {
        fun start(handler: (CapturedHttpRequest, Int) -> Unit): RedirectLoopbackServer {
            val fd = openLoopbackListener()
            val port = boundLoopbackPort(fd)
            val stopLock = PlatformReentrantLock()
            var stopped = false
            val done = dispatch_semaphore_create(0)
            val requestsLock = PlatformReentrantLock()
            val recorded = mutableListOf<CapturedHttpRequest>()
            val queue = checkNotNull(dispatch_queue_create("cc.noharry.test.redirect.loopback", null))
            dispatch_async(queue) {
                runAcceptLoop(
                    listenFd = fd,
                    isStopped = { stopLock.withLock { stopped } },
                    doneSemaphore = done,
                    requestsLock = requestsLock,
                    recorded = recorded,
                    handler = handler,
                )
            }
            return RedirectLoopbackServer(
                port = port,
                markStopped = { stopLock.withLock { stopped = true } },
                doneSemaphore = done,
                requestsLock = requestsLock,
                recorded = recorded,
            )
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun openLoopbackListener(): Int {
    val fd = socket(AF_INET, SOCK_STREAM, 0)
    check(fd >= 0) { "socket() failed: errno=$errno" }
    try {
        setRedirectSocketIntOption(fd, SO_REUSEADDR, 1)
        bindRedirectLoopback(fd)
        check(listen(fd, 8) == 0) { "listen() failed: errno=$errno" }
        return fd
    } catch (failure: Throwable) {
        close(fd)
        throw failure
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun runAcceptLoop(
    listenFd: Int,
    isStopped: () -> Boolean,
    doneSemaphore: dispatch_semaphore_t,
    requestsLock: PlatformReentrantLock,
    recorded: MutableList<CapturedHttpRequest>,
    handler: (CapturedHttpRequest, Int) -> Unit,
) {
    try {
        while (!isStopped()) {
            if (!waitReadable(listenFd, POLL_TIMEOUT_MILLIS)) continue
            if (isStopped()) break
            val clientFd = accept(listenFd, null, null)
            if (clientFd < 0) continue
            serveRedirectClient(clientFd, requestsLock, recorded, handler)
        }
    } finally {
        close(listenFd)
        dispatch_semaphore_signal(doneSemaphore)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun serveRedirectClient(
    clientFd: Int,
    requestsLock: PlatformReentrantLock,
    recorded: MutableList<CapturedHttpRequest>,
    handler: (CapturedHttpRequest, Int) -> Unit,
) {
    setRedirectSocketIntOption(clientFd, SO_NOSIGPIPE, 1)
    try {
        val captured = readCapturedHttpRequest(clientFd) ?: return
        requestsLock.withLock { recorded += captured }
        handler(captured, clientFd)
    } finally {
        close(clientFd)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun waitReadable(fd: Int, timeoutMillis: Int): Boolean = memScoped {
    val pfd = alloc<pollfd>()
    pfd.fd = fd
    pfd.events = POLLIN.toShort()
    pfd.revents = 0
    val rc = poll(pfd.ptr, 1u, timeoutMillis)
    rc > 0 && (pfd.revents.toInt() and POLLIN) != 0
}

@OptIn(ExperimentalForeignApi::class)
private fun readCapturedHttpRequest(fd: Int): CapturedHttpRequest? {
    val buffer = Buffer()
    var headerEnd = -1L
    while (headerEnd < 0L) {
        if (!readChunkInto(fd, buffer)) return null
        headerEnd = buffer.indexOf(HEADER_DELIMITER)
    }
    val headerBlock = buffer.readUtf8(headerEnd + HEADER_DELIMITER.size)
    val lines = headerBlock.split("\r\n")
    val requestParts = lines.firstOrNull().orEmpty().split(' ')
    val contentLength = lines.drop(1)
        .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.toLongOrNull()
        ?: 0L
    while (buffer.size < contentLength) {
        if (!readChunkInto(fd, buffer)) break
    }
    val body = if (contentLength > 0L) buffer.readUtf8(minOf(contentLength, buffer.size)) else ""
    return CapturedHttpRequest(
        method = requestParts.getOrElse(0) { "" },
        path = requestParts.getOrElse(1) { "/" },
        body = body,
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun readChunkInto(fd: Int, target: Buffer): Boolean {
    val chunk = ByteArray(1024)
    return chunk.usePinned { pinned ->
        var bytesRead: Long
        do {
            bytesRead = recv(fd, pinned.addressOf(0), chunk.size.convert(), 0)
        } while (bytesRead < 0L && errno == EINTR)
        if (bytesRead <= 0L) {
            false
        } else {
            target.write(chunk, 0, bytesRead.toInt())
            true
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun writeRedirectResponse(fd: Int, statusCode: Int, location: String) {
    val response = "HTTP/1.1 $statusCode Redirect\r\n" +
        "Location: $location\r\n" +
        "Content-Length: 0\r\n" +
        "Connection: close\r\n\r\n"
    sendAllText(fd, response)
}

@OptIn(ExperimentalForeignApi::class)
private fun writeOkJsonResponse(fd: Int, body: String) {
    val bodyBytes = body.encodeToByteArray()
    val header = "HTTP/1.1 200 OK\r\n" +
        "Content-Type: application/json\r\n" +
        "Content-Length: ${bodyBytes.size}\r\n" +
        "Connection: close\r\n\r\n"
    sendAllText(fd, header + body)
}

@OptIn(ExperimentalForeignApi::class)
private fun sendAllText(fd: Int, text: String) {
    val bytes = text.encodeToByteArray()
    bytes.usePinned { pinned ->
        var offset = 0
        while (offset < bytes.size) {
            val n = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0)
            if (n < 0L && errno == EINTR) continue
            if (n <= 0L) break
            offset += n.toInt()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun setRedirectSocketIntOption(fd: Int, option: Int, value: Int) = memScoped {
    val flag = alloc<IntVar>()
    flag.value = value
    setsockopt(fd, SOL_SOCKET, option, flag.ptr, sizeOf<IntVar>().convert())
}

@OptIn(ExperimentalForeignApi::class)
private fun bindRedirectLoopback(fd: Int) = memScoped {
    val addr = alloc<sockaddr_in>()
    memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
    addr.sin_len = sizeOf<sockaddr_in>().toUByte()
    addr.sin_family = AF_INET.toUByte()
    addr.sin_port = 0u
    addr.sin_addr.s_addr = 0x0100007Fu
    check(bind(fd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0) {
        "bind() failed: errno=$errno"
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun boundLoopbackPort(fd: Int): Int = memScoped {
    val addr = alloc<sockaddr_in>()
    val len = alloc<socklen_tVar>()
    len.value = sizeOf<sockaddr_in>().convert()
    check(getsockname(fd, addr.ptr.reinterpret<sockaddr>(), len.ptr) == 0) {
        "getsockname() failed: errno=$errno"
    }
    val netOrder = addr.sin_port.toInt() and 0xFFFF
    ((netOrder and 0xFF) shl 8) or ((netOrder ushr 8) and 0xFF)
}

private const val POLL_TIMEOUT_MILLIS = 25
private const val MUTATE_BODY = """{"op":"mutate"}"""
private const val DISCOVERY_BODY = """{"method":"tools/list"}"""
private val HEADER_DELIMITER = "\r\n\r\n".encodeUtf8()
private val JSON_HEADERS = mapOf("Content-Type" to "application/json")
private val MCP_VERSION_HEADERS = mapOf(
    "Content-Type" to "application/json",
    "MCP-Protocol-Version" to "2026-07-28",
)
