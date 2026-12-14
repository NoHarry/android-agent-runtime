package cc.noharry.agent.transport

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okio.IOException

class CommonTransportContractsTest {
    @Test
    fun httpTransportStreamsAndExecutesInCommonCode() = runTest {
        val transport = object : HttpTransport {
            override fun stream(request: HttpRequest): Flow<HttpEvent> = flowOf(
                HttpEvent.Response(200, mapOf("content-type" to listOf("text/event-stream"))),
                HttpEvent.Data("chunk".encodeToByteArray()),
                HttpEvent.Done,
            )

            override suspend fun execute(request: HttpRequest): HttpResponse =
                HttpResponse(statusCode = 201, body = request.body ?: ByteArray(0))
        }

        val req = HttpRequest(method = "POST", url = "https://example.test/v1", body = "hi".encodeToByteArray())
        val response = transport.execute(req)
        val events = transport.stream(req).toList()

        assertEquals(201, response.statusCode)
        assertContentEquals("hi".encodeToByteArray(), response.body)
        assertEquals(3, events.size)
        assertEquals(200, (events[0] as HttpEvent.Response).statusCode)
        assertContentEquals("chunk".encodeToByteArray(), (events[1] as HttpEvent.Data).bytes)
        assertEquals(HttpEvent.Done, events[2])
    }

    @Test
    fun webFetchTransportAndDeniedExceptionAreCommonSafe() = runTest {
        val transport = WebFetchTransport { request ->
            if (request.url.contains("private")) {
                throw NetworkAddressDeniedException("private.test")
            }
            WebFetchResponse(statusCode = 200, body = "ok".encodeToByteArray(), transferTruncated = false)
        }

        val ok = transport.execute(WebFetchRequest(url = "https://example.test", maxTransferBytes = 1024))
        assertEquals(200, ok.statusCode)

        val denied = assertFailsWith<NetworkAddressDeniedException> {
            transport.execute(WebFetchRequest(url = "https://private.test", maxTransferBytes = 1024))
        }
        assertIs<IOException>(denied)
        assertTrue(denied.message?.contains("private.test") == true)
    }

    @Test
    fun scriptHttpTransportEnforcesDistinctRequestBoundary() = runTest {
        assertFailsWith<IllegalArgumentException> {
            ScriptHttpRequest(method = "", url = "https://example.test", maxResponseBytes = 1024, timeoutMillis = 1_000L)
        }
        assertFailsWith<IllegalArgumentException> {
            ScriptHttpRequest(method = "GET", url = "https://example.test", maxResponseBytes = 0, timeoutMillis = 1_000L)
        }
        assertFailsWith<IllegalArgumentException> {
            ScriptHttpRequest(method = "GET", url = "https://example.test", maxResponseBytes = 1024, timeoutMillis = 0L)
        }

        val transport = object : ScriptHttpTransport {
            override suspend fun execute(request: ScriptHttpRequest): ScriptHttpResponse =
                ScriptHttpResponse(statusCode = 200, body = request.method.encodeToByteArray())
        }
        val response = transport.execute(
            ScriptHttpRequest(method = "GET", url = "https://api.example.test", maxResponseBytes = 4096, timeoutMillis = 5_000L),
        )
        assertEquals(200, response.statusCode)
        assertEquals("GET", response.body.decodeToString())
    }
}
