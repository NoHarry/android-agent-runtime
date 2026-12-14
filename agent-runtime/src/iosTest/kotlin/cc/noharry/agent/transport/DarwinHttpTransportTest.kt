package cc.noharry.agent.transport

import cc.noharry.agent.platform.PlatformClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.IOException
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.valueForHTTPHeaderField
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.posix.AF_INET
import platform.posix.EINTR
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
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

@OptIn(ExperimentalForeignApi::class)
class DarwinHttpTransportTest {
    @Test
    fun validatesPositiveTimeouts() {
        val defaultTransport = DarwinHttpTransport()
        assertEquals(10_000L, defaultTransport.connectTimeoutMillis)
        assertEquals(300_000L, defaultTransport.readTimeoutMillis)
        assertTrue(defaultTransport.supportsStreaming)

        assertFailsWith<IllegalArgumentException> { DarwinHttpTransport(connectTimeoutMillis = 0L) }
        assertFailsWith<IllegalArgumentException> { DarwinHttpTransport(readTimeoutMillis = -1L) }
    }

    @Test
    fun buildsNSURLRequestForGetAndPost() {
        val getReq = HttpRequest(
            method = "get",
            url = "https://example.test/items",
            headers = mapOf("Accept" to "application/json"),
        ).toNSURLRequest(timeoutMillis = 2_500L)
        assertEquals("GET", getReq.HTTPMethod)
        assertEquals("application/json", getReq.valueForHTTPHeaderField("Accept"))
        assertEquals(2.5, getReq.timeoutInterval, 0.001)
        assertNull(getReq.HTTPBody)

        val postReq = HttpRequest(
            method = "post",
            url = "https://example.test/items",
            headers = mapOf("Content-Type" to "application/json"),
            body = """{"ok":true}""".encodeToByteArray(),
        ).toNSURLRequest(timeoutMillis = 4_000L)
        assertEquals("POST", postReq.HTTPMethod)
        assertEquals("application/json", postReq.valueForHTTPHeaderField("Content-Type"))
        assertEquals(4.0, postReq.timeoutInterval, 0.001)
        assertNotNull(postReq.HTTPBody)

        assertFailsWith<IllegalArgumentException> {
            HttpRequest(method = "GET", url = "ht tp://invalid url").toNSURLRequest()
        }
    }

    @Test
    fun enforcesConnectTimeoutAgainstSilentServer() = runBlocking<Unit>(Dispatchers.Default) {
        val releaseServer = dispatch_semaphore_create(0)
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            dispatch_semaphore_wait(releaseServer, dispatch_time(0uL, 5_000_000_000L))
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 300L, readTimeoutMillis = 30_000L)
            val started = PlatformClock.monotonicMillis()
            val error = withTimeout(5_000L) {
                assertFailsWith<IOException> {
                    transport.execute(HttpRequest("GET", "http://127.0.0.1:${server.port}/silent"))
                }
            }
            val elapsed = PlatformClock.monotonicMillis() - started
            assertTrue(error.message!!.contains("HTTP connect/response-header timeout"))
            assertTrue(elapsed < 3_000L, "Expected prompt connect timeout, took ${elapsed}ms")
        } finally {
            dispatch_semaphore_signal(releaseServer)
            server.close()
        }
    }

    @Test
    fun enforcesConnectTimeoutOnStreamWhenHeadersStall() = runBlocking<Unit>(Dispatchers.Default) {
        val releaseServer = dispatch_semaphore_create(0)
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            dispatch_semaphore_wait(releaseServer, dispatch_time(0uL, 5_000_000_000L))
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 250L, readTimeoutMillis = 5_000L)
            val started = PlatformClock.monotonicMillis()
            val error = withTimeout(4_000L) {
                assertFailsWith<IOException> {
                    transport.stream(HttpRequest("GET", "http://127.0.0.1:${server.port}/stall-headers")).toList()
                }
            }
            val elapsed = PlatformClock.monotonicMillis() - started
            assertTrue(error.message!!.contains("HTTP connect/response-header timeout after 250ms"))
            assertTrue(elapsed < 2_500L, "Expected stream header timeout near 250ms, took ${elapsed}ms")
        } finally {
            dispatch_semaphore_signal(releaseServer)
            server.close()
        }
    }

    @Test
    fun allowsStreamBodyPauseLongerThanConnectTimeoutWithinReadTimeout() = runBlocking<Unit>(Dispatchers.Default) {
        val stopServer = dispatch_semaphore_create(0)
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            sendText(
                clientFd,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n",
            )
            sendChunk(clientFd, "data: chunk-1\n\n")
            dispatch_semaphore_wait(stopServer, dispatch_time(0uL, 450_000_000L))
            sendChunk(clientFd, "data: chunk-2\n\n")
            sendText(clientFd, "0\r\n\r\n")
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 200L, readTimeoutMillis = 5_000L)
            val events = withTimeout(5_000L) {
                transport.stream(HttpRequest("GET", "http://127.0.0.1:${server.port}/slow-chunks")).toList()
            }
            val response = events.first() as HttpEvent.Response
            assertEquals(200, response.statusCode)
            val body = events.filterIsInstance<HttpEvent.Data>().joinToString("") { it.bytes.decodeToString() }
            assertEquals("data: chunk-1\n\ndata: chunk-2\n\n", body)
            assertEquals(HttpEvent.Done, events.last())
        } finally {
            dispatch_semaphore_signal(stopServer)
            server.close()
        }
    }

    @Test
    fun streamsSseIncrementallyBeforeServerCompletesResponse() = runBlocking(Dispatchers.Default) {
        val releaseSecondChunk = dispatch_semaphore_create(0)
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            sendText(
                clientFd,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n",
            )
            sendChunk(clientFd, "data: first\n\n")
            dispatch_semaphore_wait(releaseSecondChunk, DISPATCH_TIME_FOREVER)
            sendChunk(clientFd, "data: second\n\n")
            sendText(clientFd, "0\r\n\r\n")
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
            val receivedChunks = mutableListOf<String>()
            var statusCode = -1
            var released = false
            withTimeout(10_000L) {
                transport.stream(HttpRequest("GET", "http://127.0.0.1:${server.port}/sse")).collect { event ->
                    when (event) {
                        is HttpEvent.Response -> statusCode = event.statusCode
                        is HttpEvent.Data -> {
                            val text = event.bytes.decodeToString()
                            receivedChunks += text
                            if (!released && receivedChunks.joinToString("").contains("data: first\n\n")) {
                                released = true
                                dispatch_semaphore_signal(releaseSecondChunk)
                            }
                        }
                        HttpEvent.Done -> Unit
                    }
                }
            }
            assertEquals(200, statusCode)
            assertTrue(released, "First SSE chunk must arrive before the second chunk is released.")
            assertEquals("data: first\n\ndata: second\n\n", receivedChunks.joinToString(""))
        } finally {
            dispatch_semaphore_signal(releaseSecondChunk)
            server.close()
        }
    }

    @Test
    fun cancelsStreamingRequestCleanlyOnFlowCancellation() = runBlocking(Dispatchers.Default) {
        val serverSawDisconnect = dispatch_semaphore_create(0)
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            sendText(
                clientFd,
                "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n",
            )
            sendChunk(clientFd, "data: keep-open\n\n")
            waitForClientClose(clientFd)
            dispatch_semaphore_signal(serverSawDisconnect)
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 30_000L)
            val events = withTimeout(10_000L) {
                transport.stream(HttpRequest("GET", "http://127.0.0.1:${server.port}/hang"))
                    .take(2)
                    .toList()
            }
            assertTrue(events[0] is HttpEvent.Response)
            assertTrue(events[1] is HttpEvent.Data)
            assertEquals("data: keep-open\n\n", (events[1] as HttpEvent.Data).bytes.decodeToString())
            val deadline = dispatch_time(0uL, 5_000_000_000L)
            assertEquals(0L, dispatch_semaphore_wait(serverSawDisconnect, deadline))
        } finally {
            server.close()
        }
    }

    @Test
    fun executesSimpleHttpRequestOverLoopback() = runBlocking(Dispatchers.Default) {
        val body = """{"status":"ok"}"""
        val server = LoopbackHttpServer.start { clientFd ->
            drainHttpRequest(clientFd)
            sendText(
                clientFd,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body",
            )
        }
        try {
            val transport = DarwinHttpTransport(connectTimeoutMillis = 5_000L, readTimeoutMillis = 15_000L)
            val response = withTimeout(10_000L) {
                transport.execute(HttpRequest("GET", "http://127.0.0.1:${server.port}/ping"))
            }
            assertEquals(200, response.statusCode)
            assertEquals(body, response.body.decodeToString())
        } finally {
            server.close()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class LoopbackHttpServer private constructor(
    private val listenFd: Int,
    val port: Int,
) : AutoCloseable {
    override fun close() {
        close(listenFd)
    }

    companion object {
        fun start(handler: (Int) -> Unit): LoopbackHttpServer {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            check(fd >= 0) { "socket() failed: errno=$errno" }
            val port = try {
                setSocketIntOption(fd, SO_REUSEADDR, 1)
                bindLoopback(fd)
                check(listen(fd, 4) == 0) { "listen() failed: errno=$errno" }
                boundPort(fd)
            } catch (failure: Throwable) {
                close(fd)
                throw failure
            }
            val queue = checkNotNull(dispatch_queue_create("cc.noharry.test.loopback", null))
            dispatch_async(queue) {
                val clientFd = accept(fd, null, null)
                if (clientFd >= 0) {
                    setSocketIntOption(clientFd, SO_NOSIGPIPE, 1)
                    try {
                        handler(clientFd)
                    } finally {
                        close(clientFd)
                    }
                }
            }
            return LoopbackHttpServer(fd, port)
        }

        private fun setSocketIntOption(fd: Int, option: Int, value: Int) = memScoped {
            val flag = alloc<IntVar>()
            flag.value = value
            setsockopt(fd, SOL_SOCKET, option, flag.ptr, sizeOf<IntVar>().convert())
        }

        private fun bindLoopback(fd: Int) = memScoped {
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

        private fun boundPort(fd: Int): Int = memScoped {
            val addr = alloc<sockaddr_in>()
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            check(getsockname(fd, addr.ptr.reinterpret<sockaddr>(), len.ptr) == 0) {
                "getsockname() failed: errno=$errno"
            }
            val netOrder = addr.sin_port.toInt() and 0xFFFF
            ((netOrder and 0xFF) shl 8) or ((netOrder ushr 8) and 0xFF)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun drainHttpRequest(fd: Int) {
    val buffer = ByteArray(1024)
    val received = StringBuilder()
    buffer.usePinned { pinned ->
        while (!received.contains("\r\n\r\n")) {
            val n = recv(fd, pinned.addressOf(0), buffer.size.convert(), 0)
            if (n <= 0L) break
            received.append(buffer.decodeToString(0, n.toInt()))
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun waitForClientClose(fd: Int) {
    val buffer = ByteArray(64)
    buffer.usePinned { pinned ->
        while (true) {
            val n = recv(fd, pinned.addressOf(0), buffer.size.convert(), 0)
            if (n == 0L) break
            if (n < 0L && errno != EINTR) break
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun sendChunk(fd: Int, payload: String) {
    val hexLen = payload.encodeToByteArray().size.toString(16)
    sendText(fd, "$hexLen\r\n$payload\r\n")
}

@OptIn(ExperimentalForeignApi::class)
private fun sendText(fd: Int, text: String) {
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
