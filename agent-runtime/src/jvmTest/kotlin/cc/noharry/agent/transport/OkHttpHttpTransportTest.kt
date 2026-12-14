package cc.noharry.agent.transport

import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A server that takes the request and never answers: a caller's timeout must end the call, not OkHttp's. */
class OkHttpHttpTransportTest {
    private lateinit var server: ServerSocket
    private val held = CopyOnWriteArrayList<Socket>()

    @Before
    fun listen() {
        server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching { held += server.accept() }
        }
    }

    @After
    fun close() {
        held.forEach { runCatching { it.close() } }
        server.close()
    }

    private val request get() = HttpRequest(url = "http://127.0.0.1:${server.localPort}/", method = "POST", body = "{}".toByteArray())

    @Test
    fun aCancelledExecuteEndsAtOnce() = runBlocking {
        val started = System.nanoTime()

        val answer = withTimeoutOrNull(TIMEOUT_MS) { OkHttpHttpTransport().execute(request) }

        assertNull(answer)
        assertTrue(elapsedMs(started) < ENDS_WITHIN_MS)
    }

    @Test
    fun aCancelledStreamEndsAtOnce() = runBlocking {
        val started = System.nanoTime()

        val events = withTimeoutOrNull(TIMEOUT_MS) { OkHttpHttpTransport().stream(request).toList() }

        assertNull(events)
        assertTrue(elapsedMs(started) < ENDS_WITHIN_MS)
    }

    @Test
    fun aHostsProxyCarriesTheCall() = runBlocking {
        val proxy = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val requestLine = CompletableFuture<String>()
        thread(isDaemon = true) {
            proxy.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                requestLine.complete(reader.readLine())
                // The whole request is read before answering: a socket closed with bytes unread may reset the answer.
                val length = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                    .firstNotNullOfOrNull { it.substringAfter("Content-Length:", "").trim().toIntOrNull() } ?: 0
                repeat(length) { reader.read() }
                socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n".toByteArray())
                socket.getOutputStream().flush()
            }
        }
        try {
            val transport = OkHttpHttpTransport(proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), proxy.localPort)))

            val answer = transport.execute(HttpRequest(url = "http://model.invalid/v1", method = "POST", body = "{}".toByteArray()))

            assertEquals(204, answer.statusCode)
            assertEquals("POST http://model.invalid/v1 HTTP/1.1", requestLine.get(1, TimeUnit.SECONDS))
        } finally {
            proxy.close()
        }
    }

    @Test
    fun aHostsReadTimeoutEndsASilentCall() = runBlocking<Unit> {
        val started = System.nanoTime()

        assertThrows(IOException::class.java) { runBlocking { OkHttpHttpTransport(readTimeoutMillis = 200).execute(request) } }

        assertTrue(elapsedMs(started) < ENDS_WITHIN_MS)
        assertThrows(IllegalArgumentException::class.java) { OkHttpHttpTransport(connectTimeoutMillis = 0) }
    }

    @Test
    fun nonRetryablePostSendsExactlyOnceOnHttp503WithZeroRetryAfter() = runBlocking {
        val requestsReceived = AtomicInteger(0)
        val server503 = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val serverThread = thread(isDaemon = true) {
            while (!server503.isClosed) {
                val socket = runCatching { server503.accept() }.getOrNull() ?: break
                runCatching {
                    socket.use { conn ->
                        requestsReceived.incrementAndGet()
                        drainHttpRequest(conn)
                        val body = "temporarily unavailable"
                        val resp = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        conn.getOutputStream().write(resp.toByteArray())
                        conn.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            val transport = OkHttpHttpTransport()
            assertTrue(transport.supportsStreaming)
            val nonRetryablePost = HttpRequest(
                method = "POST",
                url = "http://127.0.0.1:${server503.localPort}/rpc",
                headers = mapOf("Content-Type" to "application/json"),
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"pay"}}""".toByteArray(),
                retryable = false,
            )

            val executeResp = transport.execute(nonRetryablePost)
            assertEquals(503, executeResp.statusCode)
            assertEquals(1, requestsReceived.get())

            val streamEvents = transport.stream(nonRetryablePost).toList()
            val responseEvent = streamEvents.filterIsInstance<HttpEvent.Response>().single()
            assertEquals(503, responseEvent.statusCode)
            assertEquals(2, requestsReceived.get())
        } finally {
            server503.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun streamDeliversFinalMessageStopBeforeSubsequentIoExceptionAcrossFlowOn() = runBlocking {
        val stopBody =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":419,\"cache_read_input_tokens\":1026,\"output_tokens\":32}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val postStopTransport = okHttpHttpTransport(inMemoryFailingSseClient(stopBody, "socket reset after stop"))
        val modelRequest = ModelRequest(messages = listOf(ModelMessage("user", "hi")))

        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO)) {
            withContext(dispatcher) {
                repeat(100) {
                    val events = AnthropicModelClient(
                        { "unit-test-key" },
                        model = "claude-sonnet",
                        baseUrl = "https://provider.test",
                        stream = true,
                        transport = postStopTransport,
                    ).complete(modelRequest).toList()
                    assertEquals(
                        ModelEvent.UsageDelta(inputTokens = 1445, outputTokens = 32, cacheReadTokens = 1026),
                        events.filterIsInstance<ModelEvent.UsageDelta>().single(),
                    )
                    assertEquals(ModelEvent.Completed, events.last())
                }
            }
        }
    }

    @Test
    fun streamPropagatesDownstreamAuthAndMalformedErrorsOnBothDispatchers() = runBlocking {
        val authPayload = "event: error\ndata: {\"error\":{\"status_code\":401,\"message\":\"bad key\"}}\n\n"
        val unfinishedPayload =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":800,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"cut\"}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val authTransport = okHttpHttpTransport(inMemorySseClient(authPayload))
        val unfinishedTransport = okHttpHttpTransport(inMemorySseClient(unfinishedPayload))
        val modelRequest = ModelRequest(messages = listOf(ModelMessage("user", "hi")))

        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO)) {
            withContext(dispatcher) {
                val authError = collectAnthropicError(authTransport, modelRequest)
                assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED, authError.code)
                assertFalse(authError.recoverable)

                val malformedError = collectAnthropicError(unfinishedTransport, modelRequest)
                assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, malformedError.code)
            }
        }
    }

    private suspend fun collectAnthropicError(transport: HttpTransport, modelRequest: ModelRequest): ModelClientException {
        val caught = try {
            AnthropicModelClient(
                { "unit-test-key" },
                model = "claude-sonnet",
                baseUrl = "https://provider.test",
                stream = true,
                transport = transport,
            ).complete(modelRequest).toList()
            null
        } catch (error: ModelClientException) {
            error
        }
        return requireNotNull(caught)
    }

    @Test
    fun streamStillFailsOnPreStopIoExceptionAcrossFlowOn() = runBlocking {
        val preStopBody =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n"
        val preStopTransport = okHttpHttpTransport(inMemoryFailingSseClient(preStopBody, "socket reset before stop"))
        val observed = mutableListOf<ModelEvent>()

        val error = try {
            AnthropicModelClient(
                { "unit-test-key" },
                model = "claude-sonnet",
                baseUrl = "https://provider.test",
                stream = true,
                transport = preStopTransport,
            ).complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).collect { observed += it }
            null
        } catch (failure: ModelClientException) {
            failure
        }

        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, requireNotNull(error).code)
        assertEquals(listOf("partial"), observed.filterIsInstance<ModelEvent.TextDelta>().map { it.text })
        assertTrue(observed.filterIsInstance<ModelEvent.UsageDelta>().isEmpty())
        assertTrue(observed.none { it is ModelEvent.Completed })
    }

    @Test
    fun realOkHttpTransportPreservesFinalStopChunkWhenChunkedSocketDropsAfterStop() = runBlocking {
        val ssePayload =
            "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":200,\"output_tokens\":15}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val chunkedServer = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val serverThread = thread(isDaemon = true) {
            while (!chunkedServer.isClosed) {
                val socket = runCatching { chunkedServer.accept() }.getOrNull() ?: break
                runCatching {
                    socket.use { conn ->
                        drainHttpRequest(conn)
                        val chunkBytes = ssePayload.toByteArray()
                        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n" +
                            "${chunkBytes.size.toString(16)}\r\n"
                        conn.getOutputStream().write(header.toByteArray())
                        conn.getOutputStream().write(chunkBytes)
                        conn.getOutputStream().write("\r\n".toByteArray())
                        conn.getOutputStream().flush()
                    }
                }
            }
        }
        try {
            val transport = OkHttpHttpTransport()
            repeat(20) {
                val events = AnthropicModelClient(
                    { "unit-test-key" },
                    model = "claude-sonnet",
                    baseUrl = "http://127.0.0.1:${chunkedServer.localPort}",
                    stream = true,
                    transport = transport,
                ).complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
                assertEquals(
                    ModelEvent.UsageDelta(inputTokens = 200, outputTokens = 15),
                    events.filterIsInstance<ModelEvent.UsageDelta>().single(),
                )
                assertEquals(ModelEvent.Completed, events.last())
            }
        } finally {
            chunkedServer.close()
            serverThread.join(1_000L)
        }
    }

    @Test
    fun callbackFlowCloseWithErrorDrainsBufferedStopChunkBeforeFailure() = runBlocking {
        val stopChunk =
            ("data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":300,\"output_tokens\":25}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n").toByteArray()
        val transport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = callbackFlow {
                val worker = thread(isDaemon = true) {
                    trySendBlocking(HttpEvent.Response(200))
                    trySendBlocking(HttpEvent.Data(stopChunk))
                    close(IOException("darwin post-stop close"))
                }
                awaitClose { worker.interrupt() }
            }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
        repeat(100) {
            val events = AnthropicModelClient(
                { "unit-test-key" },
                model = "claude-sonnet",
                baseUrl = "https://provider.test",
                stream = true,
                transport = transport,
            ).complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
            assertEquals(
                ModelEvent.UsageDelta(inputTokens = 300, outputTokens = 25),
                events.filterIsInstance<ModelEvent.UsageDelta>().single(),
            )
            assertEquals(ModelEvent.Completed, events.last())
        }
    }

    private fun inMemorySseClient(payload: String): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(payload.toByteArray().let { bytes -> Buffer().write(bytes).asResponseBody("text/event-stream".toMediaType(), bytes.size.toLong()) })
                    .build()
            }
            .build()

    private fun inMemoryFailingSseClient(payload: String, errorMessage: String): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val source = OneChunkThenFailSource(payload.toByteArray(), errorMessage)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(source.buffer().asResponseBody("text/event-stream".toMediaType(), -1L))
                    .build()
            }
            .build()

    private class OneChunkThenFailSource(
        private val bytes: ByteArray,
        private val errorMessage: String,
    ) : Source {
        private var delivered = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (!delivered) {
                delivered = true
                sink.write(bytes)
                return bytes.size.toLong()
            }
            throw IOException(errorMessage)
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    private fun drainHttpRequest(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader()
        var contentLength = 0
        reader.readLine()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        repeat(contentLength) { reader.read() }
    }

    private fun elapsedMs(started: Long) = (System.nanoTime() - started) / 1_000_000
}

private const val TIMEOUT_MS = 300L
private const val ENDS_WITHIN_MS = 3_000L
