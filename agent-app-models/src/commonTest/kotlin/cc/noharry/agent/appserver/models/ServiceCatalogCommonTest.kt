package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.models.deepseek.isDeepSeekUrl
import cc.noharry.agent.appserver.protocol.CalendarDate
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Multiplatform tests verifying the build-time embedded `services.json` catalog loads identically on JVM, Android,
 * and iOS Simulator Arm64 with zero Java/Android resource dependencies.
 */
class ServiceCatalogCommonTest {
    @Test
    fun embeddedCatalogLoadsAllFourteenServicesInOrder() {
        val services = CoreServiceCatalog.services
        assertEquals(1, CoreServiceCatalog.format)
        assertEquals(EXPECTED_SERVICE_IDS, services.map { it.id })
        assertEquals(EXPECTED_SERVICE_IDS, CoreServiceCatalog.parseJson(CoreServiceCatalog.embeddedJson).map { it.id })
        services.forEach { service ->
            service.endpoints.forEach { endpoint ->
                assertTrue(endpoint.baseUrl.startsWith("https://"), endpoint.baseUrl)
                assertFalse(endpoint.baseUrl.endsWith("/"), endpoint.baseUrl)
                assertTrue(service.serves(endpoint.baseUrl), "${service.id} must serve ${endpoint.baseUrl}")
            }
            service.modelsUrl?.let { url ->
                assertTrue(url.startsWith("https://") && service.serves(url), "${service.id} modelsUrl=$url")
            }
            assertTrue(service.keyPages.isNotEmpty(), "${service.id} must have keyPages")
        }
    }

    @Test
    fun coreServicesExposeDocumentedFactsDefaultsAndPricing() {
        val day = CalendarDate(2026, 11, 11)
        val deepSeek = CoreServiceCatalog.service("deepseek")
        assertEquals("deepseek-flash", deepSeek.defaultModel)
        assertTrue(deepSeek.balance && deepSeek.relayCheck)
        val flash = assertNotNull(deepSeek.model("deepseek-v4-flash"))
        assertEquals("deepseek-flash", flash.id)
        assertEquals(1_048_576L, flash.facts.contextWindow)
        assertEquals(true, flash.facts.imageInput)
        assertEquals(true, flash.facts.toolCalls)
        assertEquals("CNY", flash.priceIn("", day)?.currency)
        assertEquals(2.0, flash.priceIn("", day)?.input)

        val openAi = CoreServiceCatalog.service("openai")
        assertEquals(ProviderEndpoint.RESPONSES, openAi.endpoints.first().endpoint)
        assertEquals("gpt-6.1-sol", openAi.defaultModel)

        val anthropic = CoreServiceCatalog.service("anthropic")
        assertEquals(ProviderEndpoint.MESSAGES, anthropic.endpoints.first().endpoint)
        assertEquals("claude-sonnet-5-5", anthropic.defaultModel)

        val ollama = CoreServiceCatalog.service("ollama")
        assertNull(ollama.defaultModel)
        listOf("", ":cloud", ":latest", ":1017-cloud").forEach { tag ->
            val model = assertNotNull(ollama.model("deepseek-v4.1-flash$tag"))
            assertEquals(1_048_576L, model.facts.contextWindow)
            assertEquals(true, model.facts.toolCalls)
        }
    }

    @Test
    fun regionalAndScheduledPricesResolveWithCalendarDate() {
        val baseDay = CalendarDate(2026, 11, 11)
        val kimi = assertNotNull(CoreServiceCatalog.service("moonshot").model("kimi-k3.1-pro"))
        assertEquals("CNY", kimi.priceIn("cn", baseDay)?.currency)
        assertEquals(13.0, kimi.priceIn("cn", baseDay)?.input)
        assertEquals("USD", kimi.priceIn("global", baseDay)?.currency)
        assertEquals(2.0, kimi.priceIn("global", baseDay)?.input)

        val qwen = CoreServiceCatalog.service("dashscope")
        val euRegion = qwen.regionOf("https://ws.eu-central-1.maas.aliyuncs.com/compatible-mode/v1")
        assertNull(qwen.model("qwen3.8-max")!!.priceIn(euRegion, baseDay))
        assertEquals("global", qwen.regionOf("https://ws.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1"))

        val gemini = CoreServiceCatalog.service("gemini")
        assertEquals(2.0, gemini.model("gemini-4-carbon")!!.priceIn("", CalendarDate(2026, 11, 30))?.input)
        assertEquals(4.0, gemini.model("gemini-4-carbon")!!.priceIn("", CalendarDate(2026, 12, 1))?.input)
        assertEquals(0.75, gemini.model("gemini-3.8-flash")!!.priceIn("", CalendarDate(2026, 12, 31))?.input)
        assertEquals(1.5, gemini.model("gemini-3.8-flash")!!.priceIn("", CalendarDate(2027, 1, 1))?.input)
    }

    @Test
    fun pureKotlinUrlParserAndDeepSeekUrlCheckMatchSecurityBoundaries() {
        assertTrue("https://api.deepseek.com/anthropic".isDeepSeekUrl())
        assertTrue(" https://API.DeepSeek.com:443/v1 ".isDeepSeekUrl())
        listOf(
            "http://api.deepseek.com/v1",
            "https://api.deepseek.com:8443/v1",
            "https://api.deepseek.com.evil.test/v1",
            "https://user@api.deepseek.com/v1",
            "https://evil.test/api.deepseek.com",
            "not a url",
            "",
        ).forEach { candidate ->
            assertFalse(candidate.isDeepSeekUrl(), "must reject $candidate")
        }
        assertEquals("api.openai.com", "https://api.openai.com/v1".modelUrlHost())
        assertEquals("[::1]", "http://[::1]:8080/v1".modelUrlHost())
    }

    private companion object {
        val EXPECTED_SERVICE_IDS = listOf(
            "deepseek", "openai", "anthropic", "gemini", "xai", "openrouter", "groq",
            "moonshot", "zhipu", "dashscope", "volcengine", "minimax", "siliconflow", "ollama",
        )
    }
}
