package cc.noharry.agent.kit.web

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalAgentRuntimeApi::class)
class WebSearchAndHtmlTest {
    @Test
    fun extractHtmlTextStripsScriptsStylesCommentsAndDecodesEntities() {
        val html = """
            <html><head><title>Hidden</title><style>.a{color:red}</style></head>
            <body>
              <!-- ignore me -->
              <h1>Hello &amp; Welcome</h1>
              <script>alert("xss")</script>
              <p>A &lt; B &nbsp; &quot;quoted&quot; &#39;ok&#39;</p>
            </body></html>
        """.trimIndent()
        val extracted = extractHtmlText(html)
        assertEquals("Hello & Welcome\nA < B \"quoted\" 'ok'", extracted)
    }

    @Test
    fun runWebSearchValidatesArgumentsAndEncodesStructuredResults() = runTest {
        assertNotNull(webSearchArgumentsError("""{"query":"   "}"""))
        assertNull(webSearchArgumentsError("""{"query":"kotlin multiplatform","count":2}"""))

        val provider = object : WebSearchProvider {
            override val label: String = "mock-search"
            override suspend fun search(query: String, count: Int): List<WebSearchResult> = listOf(
                WebSearchResult("KMP", "https://kotlinlang.org", "Multiplatform guide", site = "kotlinlang.org", date = "2026-01-01"),
                WebSearchResult("Second", "https://example.com", "Second hit"),
            )
        }
        val encoded = Json.parseToJsonElement(
            runWebSearch(provider, """{"query":"kmp","count":1}"""),
        ).jsonObject
        assertTrue(encoded.getValue("ok").jsonPrimitive.boolean)
        assertEquals("kmp", encoded.getValue("query").jsonPrimitive.content)
        val results = encoded.getValue("results").jsonArray
        assertEquals(1, results.size)
        assertEquals("KMP", results[0].jsonObject.getValue("title").jsonPrimitive.content)
    }

    @Test
    fun runWebSearchReportsProviderFailuresCleanly() = runTest {
        val failing = object : WebSearchProvider {
            override val label: String = "broken"
            override suspend fun search(query: String, count: Int): List<WebSearchResult> =
                error("upstream 503")
        }
        val encoded = Json.parseToJsonElement(
            runWebSearch(failing, """{"query":"status"}"""),
        ).jsonObject
        assertFalse(encoded.getValue("ok").jsonPrimitive.boolean)
        assertTrue(encoded.getValue("retryable").jsonPrimitive.boolean)
        assertTrue(encoded.getValue("message").jsonPrimitive.content.contains("upstream 503"))
    }
}
