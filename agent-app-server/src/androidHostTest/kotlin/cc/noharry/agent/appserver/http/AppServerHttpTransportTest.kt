package cc.noharry.agent.appserver.http

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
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
}
