package cc.noharry.agent.appserver.http

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.model.AnthropicModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AppServerHttpTransportTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun postDoesNotReplayOnHttp503WithRetryAfterZero() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("duplicate-must-not-run"))
            val request = HttpRequest(
                method = "POST",
                url = server.url("/v1/messages").toString(),
                headers = mapOf("Content-Type" to "application/json"),
                body = """{"hello":"world"}""".toByteArray(),
            )

            val response = AppServerHttpTransport(app).execute(request)
            assertEquals(503, response.statusCode)
            assertEquals("busy", response.body.decodeToString())
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun streamedPostDoesNotReplayOnHttp503WithRetryAfterZero() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("overloaded"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("duplicate-must-not-run"))
            val request = HttpRequest(
                method = "POST",
                url = server.url("/v1/stream").toString(),
                body = """{"stream":true}""".toByteArray(),
            )

            val events = AppServerHttpTransport(app).stream(request).toList()
            val status = events.filterIsInstance<HttpEvent.Response>().single().statusCode
            assertEquals(503, status)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun redirectedPostStillDoesNotReplayOn503AtTarget() = runBlocking {
        MockWebServer().use { target ->
            MockWebServer().use { origin ->
                origin.enqueue(MockResponse().setResponseCode(307).setHeader("Location", target.url("/v1/messages")))
                target.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("target-busy"))
                target.enqueue(MockResponse().setResponseCode(200).setBody("duplicate"))
                val request = HttpRequest("POST", origin.url("/v1/messages").toString(), body = "{}".toByteArray())

                val response = AppServerHttpTransport(app, followRedirects = true).execute(request)
                assertEquals(503, response.statusCode)
                assertEquals(1, origin.requestCount)
                assertEquals(1, target.requestCount)
            }
        }
    }

    @Test
    fun streamPreservesFinalMessageStopBeforeSubsequentIoExceptionAcrossFlowOn() = runBlocking {
        val stopBody =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":419,\"cache_read_input_tokens\":1026,\"output_tokens\":32}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val postStopTransport = inMemoryAppServerStreamTransport(stopBody, "socket reset after stop")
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
        val modelRequest = ModelRequest(messages = listOf(ModelMessage("user", "hi")))
        MockWebServer().use { server ->
            val transport = AppServerHttpTransport(app)
            val baseUrl = server.url("").toString().removeSuffix("/")
            for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO)) {
                withContext(dispatcher) {
                    server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "text/event-stream").setBody(authPayload))
                    val authError = collectAnthropicError(transport, baseUrl, modelRequest)
                    assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED, authError.code)
                    assertFalse(authError.recoverable)

                    server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "text/event-stream").setBody(unfinishedPayload))
                    val malformedError = collectAnthropicError(transport, baseUrl, modelRequest)
                    assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, malformedError.code)
                }
            }
        }
    }

    @Test
    fun streamFlowIsSafelyRecollectable() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("first-stream"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("second-stream"))
            val request = HttpRequest(
                method = "POST",
                url = server.url("/v1/stream").toString(),
                headers = mapOf("Content-Type" to "application/json"),
                body = """{"stream":true}""".toByteArray(),
            )
            val flow = AppServerHttpTransport(app).stream(request)

            val first = flow.toList()
            val second = flow.toList()

            assertEquals(200, first.filterIsInstance<HttpEvent.Response>().single().statusCode)
            assertEquals("first-stream", first.filterIsInstance<HttpEvent.Data>().joinToString("") { it.bytes.decodeToString() })
            assertEquals(HttpEvent.Done, first.last())
            assertEquals(200, second.filterIsInstance<HttpEvent.Response>().single().statusCode)
            assertEquals("second-stream", second.filterIsInstance<HttpEvent.Data>().joinToString("") { it.bytes.decodeToString() })
            assertEquals(HttpEvent.Done, second.last())
            assertEquals(2, server.requestCount)
        }
    }

    private suspend fun collectAnthropicError(
        transport: HttpTransport,
        baseUrl: String,
        modelRequest: ModelRequest,
    ): ModelClientException {
        val caught = try {
            AnthropicModelClient(
                { "unit-test-key" },
                model = "claude-sonnet",
                baseUrl = baseUrl,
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
        val preStopTransport = inMemoryAppServerStreamTransport(preStopBody, "socket reset before stop")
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
    fun cancelledStreamAndExecutePropagateCancellationWithoutIoException() = runBlocking {
        val held = CopyOnWriteArrayList<Socket>()
        val silentServer = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val acceptedStream = CompletableDeferred<Unit>()
        val acceptedExecute = CompletableDeferred<Unit>()
        val serverThread = thread(isDaemon = true) {
            while (!silentServer.isClosed) {
                val socket = runCatching { silentServer.accept() }.getOrNull() ?: break
                held += socket
                if (!acceptedStream.isCompleted) acceptedStream.complete(Unit) else acceptedExecute.complete(Unit)
            }
        }
        try {
            val transport = AppServerHttpTransport(app)
            val req = HttpRequest("POST", "http://127.0.0.1:${silentServer.localPort}/v1/messages", body = "{}".toByteArray())
            assertCancelsWithCancellationException(acceptedStream) { transport.stream(req).toList() }
            assertCancelsWithCancellationException(acceptedExecute) { transport.execute(req) }
        } finally {
            held.forEach { runCatching { it.close() } }
            silentServer.close()
            serverThread.join(1_000L)
        }
    }

    private suspend fun assertCancelsWithCancellationException(
        started: CompletableDeferred<Unit>,
        block: suspend () -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        var failure: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try { block() } catch (t: Throwable) { failure = t; throw t }
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue("expected CancellationException, got $failure", failure is CancellationException)
    }

    private fun inMemoryAppServerStreamTransport(payload: String, errorMessage: String): HttpTransport {
        val client = OkHttpClient.Builder()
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
        return object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> =
                streamAppServerCall { client.newCall(Request.Builder().url(request.url).build()) }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
    }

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
}
