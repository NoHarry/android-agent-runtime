package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class RedirectIsolationTest {
    @Test
    fun defaultTransportNeverContactsRedirectTargetForExecuteOrStream() = runBlocking {
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val target = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger()
        target.createContext("/") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        origin.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${target.address.port}/elsewhere")
            exchange.responseHeaders.add("Connection", "close")
            exchange.sendResponseHeaders(exchange.requestURI.path.drop(1).toInt(), -1)
            exchange.close()
        }
        target.start()
        origin.start()
        try {
            val http = defaultAgentModelsHttpTransport()
            val headers = listOf("Authorization", "x-api-key", "api-key", "x-goog-api-key").associateWith { "fixture" }
            for (status in listOf(301, 302, 303, 307, 308)) {
                for (retryable in listOf(false, true)) {
                    val url = "http://127.0.0.1:${origin.address.port}/$status"
                    val req = HttpRequest("POST", url, headers, retryable = retryable)
                    assertEquals(status, http.execute(req).statusCode)
                    val response = http.stream(req).toList().filterIsInstance<HttpEvent.Response>().single()
                    assertEquals(status, response.statusCode)
                    assertEquals(0, hits.get())
                }
            }
        } finally {
            origin.stop(0)
            target.stop(0)
        }
    }
}
