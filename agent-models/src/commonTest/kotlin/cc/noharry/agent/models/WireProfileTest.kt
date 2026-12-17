package cc.noharry.agent.models

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalAgentRuntimeApi::class)
class WireProfileTest {
    private val request = ModelRequest(emptyList())

    private fun profile(config: ModelClientConfig): String =
        ModelClients.create(config, ModelTestTransport(byteArrayOf())).wireProfile(request)

    @Test
    fun everyCanonicalIdTracksOutputLimitsAndStreamingWithoutCredentials() {
        for (api in ModelApi.KNOWN) {
            val config = ModelClientConfig(
                providerId = api,
                model = "model",
                vertexProject = "demo",
                maxOutputTokens = 321,
                auth = ModelAuth.Bearer("private-token"),
                headers = mapOf("custom" to "private-header"),
            )
            val initial = profile(config)
            assertTrue("321" in initial, api)
            assertTrue("stream=true" in initial, api)
            assertFalse("private-" in initial)
            assertNotEquals(initial, profile(config.copy(maxOutputTokens = 123)), api)
            assertNotEquals(initial, profile(config.copy(stream = false)), api)
            assertEquals(initial, profile(config.copy(auth = ModelAuth.Bearer("other"), headers = emptyMap())))
        }
    }

    @Test
    fun profilesTrackProviderSpecificEffectiveOptions() {
        val bedrock = ModelClientConfig("bedrock", "m", auth = ModelAuth.AwsSigV4("private-id", "private-secret", "private-session"))
        assertFalse("private-" in profile(bedrock))
        assertEquals(profile(bedrock), profile(bedrock.copy(promptCaching = false)))
        assertNotEquals(profile(bedrock), profile(bedrock.copy(promptCaching = true)))
        assertNotEquals(profile(bedrock), profile(bedrock.copy(region = "eu-west-1")))
        val vertex = ModelClientConfig("vertex", "m", vertexProject = "demo", auth = ModelAuth.ApiKey("private-key"))
        assertNotEquals(profile(vertex), profile(vertex.copy(vertexLocation = "us-central1")))
        val mistral = ModelClientConfig("mistral", "m", auth = ModelAuth.Bearer("private-token"))
        assertNotEquals(profile(mistral), profile(mistral.copy(reasoningEffort = "high")))
        val azure = ModelClientConfig("azure", "m", auth = ModelAuth.ApiKey("private-key"))
        assertNotEquals(profile(azure), profile(azure.copy(api = ModelApi.OPENAI_COMPLETIONS)))
        assertNotEquals(profile(azure), profile(azure.copy(azureDeployment = "deployment")))
        val codex = ModelClientConfig("codex", "m", auth = ModelAuth.OpenAiCodexOAuth("private-token", "private-account"))
        assertFalse("private-" in profile(codex))
    }
}
