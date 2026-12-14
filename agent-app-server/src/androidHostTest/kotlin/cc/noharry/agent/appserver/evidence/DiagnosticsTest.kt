package cc.noharry.agent.appserver.evidence
import cc.noharry.agent.appserver.http.streamAppServerCall
import cc.noharry.agent.appserver.usage.TokenDelta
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
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test
    fun requestAndResponseLogsAreRedactedAndSummarized() {
        val logged = StringBuilder()
        val entries = mutableListOf<DiagnosticEntry>()
        val diagnostics = AppDiagnostics(
            logKey = "diagnostics-test",
            appendTransport = { entry, _ -> logged.append(entry.body).append("\n") },
            onEntry = { entries += it },
            nowMillis = { 123L },
        )

        val requestId = diagnostics.recordRequest(
            provider = "OpenAI",
            mode = "execute",
            request = HttpRequest(
                method = "POST",
                url = "https://provider.test/v1/chat/completions",
                headers = mapOf("Authorization" to "Bearer sk-unitsecret123"),
                body = providerBody().toByteArray(Charsets.UTF_8),
            ),
        )
        diagnostics.recordResponse(
            provider = "OpenAI",
            mode = "execute",
            callId = requestId,
            response = HttpResponse(400, body = """{"error":"bad request"}""".toByteArray(Charsets.UTF_8)),
        )

        kotlinx.coroutines.runBlocking { diagnostics.flush() }
        val log = logged.toString()
        // Request is file-only; failed response (400) still surfaces one UI entry.
        assertEquals(1, entries.size)
        assertTrue(entries.single().title.contains("Provider response"))
        assertTrue(log.contains("status=400"))
        assertTrue(log.contains("model=deepseek-v4-pro"))
        assertTrue(log.contains("roles=user/assistant/tool"))
        assertTrue(log.contains("toolResultMessages=1"))
        assertTrue(log.contains("read_file"))
        assertFalse(log.contains("sk-unitsecret123"))
        assertFalse(entries.joinToString("\n") { it.body }.contains("sk-unitsecret123"))
    }

    @Test
    fun redactionCoversBearerTokensAndJsonSecrets() {
        val redacted = """
            {"api_key":"sk-jsonsecret123","note":"Bearer sk-bearersecret123","raw":"sk-rawsecret123"}
        """.trimIndent().redacted()

        assertFalse(redacted.contains("sk-jsonsecret123"))
        assertFalse(redacted.contains("sk-bearersecret123"))
        assertFalse(redacted.contains("sk-rawsecret123"))
        assertTrue(redacted.contains("<redacted>"))
        assertTrue(redacted.contains("sk-REDACTED"))
    }

    @Test
    fun streamDoneLogsChunkSummaryAndRedactedBodyPrefix() {
        val logged = StringBuilder()
        val entries = mutableListOf<DiagnosticEntry>()
        val diagnostics = AppDiagnostics(
            logKey = "diagnostics-test",
            appendTransport = { entry, _ -> logged.append(entry.body).append("\n") },
            onEntry = { entries += it },
            nowMillis = { 456L },
        )

        diagnostics.recordStreamDone(
            provider = "OpenAI",
            callId = 3,
            chunks = 2,
            bytes = 128,
            bodyPrefix = """data: {"api_key":"sk-streamsecret123","content":"ok"}""",
        )

        kotlinx.coroutines.runBlocking { diagnostics.flush() }
        val log = logged.toString()
        assertTrue(log.contains("chunks=2 bytes=128"))
        assertTrue(log.contains("bodyPrefix=data:"))
        assertFalse(log.contains("sk-streamsecret123"))
        // Successful stream completion stays off the conversation timeline.
        assertEquals(0, entries.size)
    }

    @Test
    fun responseEmitsTokenUsageWithoutRawBodyInUiEntry() {
        val logged = StringBuilder()
        val entries = mutableListOf<DiagnosticEntry>()
        val usages = mutableListOf<TokenDelta>()
        val diagnostics = AppDiagnostics(
            logKey = "diagnostics-test",
            appendTransport = { entry, _ -> logged.append(entry.body).append("\n") },
            onEntry = { entries += it },
            onTokenUsage = { usages += it },
            nowMillis = { 789L },
        )

        diagnostics.recordResponse(
            provider = "OpenAI",
            mode = "execute",
            callId = 7,
            response = HttpResponse(
                200,
                body = """{"usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14}}"""
                    .toByteArray(Charsets.UTF_8),
            ),
        )

        assertEquals(1, usages.size)
        assertEquals(10, usages.single().inputTokens)
        // Successful responses stay file-only; token usage still reaches the board.
        assertTrue(entries.isEmpty())
        kotlinx.coroutines.runBlocking { diagnostics.flush() }
        assertTrue(logged.toString().contains("prompt_tokens"))
    }

    @Test
    fun loggingHttpTransportSkipsFailureLoggingWhenCancelled() = runBlocking {
        val logged = StringBuilder()
        val entries = mutableListOf<DiagnosticEntry>()
        val diagnostics = AppDiagnostics(
            logKey = "diagnostics-cancel-test",
            appendTransport = { entry, _ -> logged.append(entry.title).append(' ').append(entry.body).append('\n') },
            onEntry = { entries += it },
            nowMillis = { 999L },
        )
        val startedStream = CompletableDeferred<Unit>()
        val startedExecute = CompletableDeferred<Unit>()
        val transport = diagnostics.wrapTransport("OpenAI", cancelToIoTransport(startedStream, startedExecute))
        val request = HttpRequest("POST", "https://provider.test/v1/responses", body = "{}".toByteArray())

        assertCancelledTransportCall(startedStream) { transport.stream(request).toList() }
        assertCancelledTransportCall(startedExecute) { transport.execute(request) }

        diagnostics.flush()
        assertTrue("cancelled requests must not surface failure entries: $entries", entries.isEmpty())
        assertFalse("cancelled requests must not log transport failures: $logged", logged.toString().contains("failed", ignoreCase = true))
    }

    @Test
    fun loggingHttpTransportDoesNotLogDownstreamParserFailuresOnDefaultOrIoDispatchers() = runBlocking {
        val authSse = "event: error\ndata: {\"error\":{\"status_code\":401,\"message\":\"bad key\"}}\n\n"
        val unfinishedSse =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":800,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"cut\"}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val logged = StringBuilder()
        val entries = mutableListOf<DiagnosticEntry>()
        val diagnostics = AppDiagnostics(
            logKey = "diagnostics-downstream-test",
            appendTransport = { entry, _ -> logged.append(entry.title).append(' ').append(entry.body).append('\n') },
            onEntry = { entries += it },
            nowMillis = { 1000L },
        )
        val modelRequest = ModelRequest(messages = listOf(ModelMessage("user", "hi")))

        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO)) {
            withContext(dispatcher) {
                val authError = collectAnthropicFailure(diagnostics.wrapTransport("Anthropic", sseStreamTransport(authSse)), modelRequest)
                assertEquals(RuntimeErrorCode.PROVIDER_AUTH_FAILED, authError.code)
                assertFalse(authError.recoverable)

                val malformedError = collectAnthropicFailure(diagnostics.wrapTransport("Anthropic", sseStreamTransport(unfinishedSse)), modelRequest)
                assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, malformedError.code)
            }
        }
        diagnostics.flush()
        assertTrue("downstream parser errors must not log transport failure entries: $entries", entries.isEmpty())
        assertFalse("downstream parser errors must not log transport failures: $logged", logged.toString().contains("Provider transport failure"))
    }

    @Test
    fun loggingHttpTransportPreservesPostStopFifoAndLogsRealUpstreamFailuresOnBothDispatchers() = runBlocking {
        val stopBody =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14313,\"output_tokens\":0}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "data: {\"type\":\"message_delta\",\"usage\":{\"input_tokens\":419,\"cache_read_input_tokens\":1026,\"output_tokens\":32}}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
        val preStopBody =
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":500,\"output_tokens\":0}}}\n\n"
        val modelRequest = ModelRequest(messages = listOf(ModelMessage("user", "hi")))

        val stopEntries = mutableListOf<DiagnosticEntry>()
        val stopDiagnostics = AppDiagnostics(logKey = "diagnostics-post-stop", onEntry = { stopEntries += it }, nowMillis = { 1001L })
        val postStop = stopDiagnostics.wrapTransport("Anthropic", sseStreamTransport(stopBody, trailingError = "reset after stop"))
        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO)) {
            withContext(dispatcher) {
                repeat(100) {
                    val events = AnthropicModelClient({ "k" }, "claude-sonnet", "https://provider.test", stream = true, transport = postStop)
                        .complete(modelRequest).toList()
                    assertEquals(ModelEvent.Completed, events.last())
                }
            }
        }
        assertTrue("post-stop reset must not log transport failure: $stopEntries", stopEntries.isEmpty())

        val failEntries = mutableListOf<DiagnosticEntry>()
        val failDiagnostics = AppDiagnostics(logKey = "diagnostics-pre-stop", onEntry = { failEntries += it }, nowMillis = { 1002L })
        val preStop = failDiagnostics.wrapTransport("Anthropic", sseStreamTransport(preStopBody, trailingError = "reset before stop"))
        val transportError = withContext(Dispatchers.IO) { collectAnthropicFailure(preStop, modelRequest) }
        assertEquals(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, transportError.code)
        assertEquals(1, failEntries.count { it.title.startsWith("Provider transport failure") })
    }

    private suspend fun collectAnthropicFailure(transport: HttpTransport, modelRequest: ModelRequest): ModelClientException {
        val caught = try {
            AnthropicModelClient({ "k" }, "claude-sonnet", "https://provider.test", stream = true, transport = transport)
                .complete(modelRequest).toList()
            null
        } catch (error: ModelClientException) {
            error
        }
        return requireNotNull(caught)
    }

    private fun sseStreamTransport(payload: String, trailingError: String? = null): HttpTransport {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = if (trailingError == null) {
                    val bytes = payload.toByteArray()
                    Buffer().write(bytes).asResponseBody("text/event-stream".toMediaType(), bytes.size.toLong())
                } else {
                    OneChunkThenFailSseSource(payload.toByteArray(), trailingError)
                        .buffer()
                        .asResponseBody("text/event-stream".toMediaType(), -1L)
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()
        return object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> =
                streamAppServerCall { client.newCall(Request.Builder().url(request.url).build()) }
            override suspend fun execute(request: HttpRequest): HttpResponse = error("streaming only")
        }
    }

    private class OneChunkThenFailSseSource(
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

    private fun cancelToIoTransport(
        startedStream: CompletableDeferred<Unit>,
        startedExecute: CompletableDeferred<Unit>,
    ): HttpTransport = object : HttpTransport {
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            startedStream.complete(Unit)
            try { awaitCancellation() } catch (_: CancellationException) { throw IOException("Canceled") }
        }
        override suspend fun execute(request: HttpRequest): HttpResponse {
            startedExecute.complete(Unit)
            try { awaitCancellation() } catch (_: CancellationException) { throw IOException("Canceled") }
        }
    }

    private suspend fun assertCancelledTransportCall(
        started: CompletableDeferred<Unit>,
        block: suspend () -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        var error: Throwable? = null
        val job = launch(Dispatchers.IO) {
            try { block() } catch (t: Throwable) { error = t; throw t }
        }
        started.await()
        job.cancel()
        job.join()
        assertTrue("expected CancellationException, got $error", error is CancellationException)
    }
}

private fun providerBody(): String =
    """
        {
          "model": "deepseek-v4-pro",
          "stream": false,
          "messages": [
            {"role": "user", "content": "debug"},
            {
              "role": "assistant",
              "content": "",
              "tool_calls": [
                {
                  "id": "call_00_debug",
                  "type": "function",
                  "function": {"name": "read_file", "arguments": "{\"path\":\"/mcp/servers.json\"}"}
                }
              ]
            },
            {"role": "tool", "tool_call_id": "call_00_debug", "content": "{\"ok\":true}"}
          ],
          "tools": [
            {
              "type": "function",
              "function": {"name": "read_file", "parameters": {"type": "object"}}
            }
          ]
        }
    """.trimIndent()
