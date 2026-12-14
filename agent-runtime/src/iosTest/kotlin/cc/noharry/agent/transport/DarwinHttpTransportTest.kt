package cc.noharry.agent.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.valueForHTTPHeaderField

class DarwinHttpTransportTest {
    @Test
    fun validatesPositiveTimeouts() {
        val defaultTransport = DarwinHttpTransport()
        assertEquals(10_000L, defaultTransport.connectTimeoutMillis)
        assertEquals(300_000L, defaultTransport.readTimeoutMillis)

        assertFailsWith<IllegalArgumentException> { DarwinHttpTransport(connectTimeoutMillis = 0L) }
        assertFailsWith<IllegalArgumentException> { DarwinHttpTransport(readTimeoutMillis = -1L) }
    }

    @Test
    fun buildsNSURLRequestForGetAndPost() {
        val getReq = HttpRequest(
            method = "get",
            url = "https://example.test/items",
            headers = mapOf("Accept" to "application/json"),
        ).toNSURLRequest()
        assertEquals("GET", getReq.HTTPMethod)
        assertEquals("application/json", getReq.valueForHTTPHeaderField("Accept"))
        assertNull(getReq.HTTPBody)

        val postReq = HttpRequest(
            method = "post",
            url = "https://example.test/items",
            headers = mapOf("Content-Type" to "application/json"),
            body = """{"ok":true}""".encodeToByteArray(),
        ).toNSURLRequest()
        assertEquals("POST", postReq.HTTPMethod)
        assertEquals("application/json", postReq.valueForHTTPHeaderField("Content-Type"))
        assertNotNull(postReq.HTTPBody)

        assertFailsWith<IllegalArgumentException> {
            HttpRequest(method = "GET", url = "ht tp://invalid url").toNSURLRequest()
        }
    }
}
