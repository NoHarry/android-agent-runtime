package cc.noharry.agent.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CredentialIsolationTest {
    @Test
    fun configurationStringsOmitHeaderValuesAndCredentials() {
        val headers = mapOf("X-Api-Key" to "secret-xyz-123")
        val config = ModelClientConfig("openai", "m", auth = ModelAuth.ApiKey("private-key"), headers = headers)
        val endpoint = ProviderEndpointSpec(ModelApi.OPENAI_RESPONSES, "https://example.org", headers = headers)
        val provider = ModelClients.provider("openai")!!.copy(defaultHeaders = headers, endpoints = listOf(endpoint))
        for (item in listOf(config, ModelClients.resolve(config), endpoint, provider)) {
            assertFalse("secret-xyz-123" in item.toString())
            assertFalse("private-key" in item.toString())
        }
    }

    @Test
    fun everyCredentialRedactsItsSecretsEvenWhenNested() {
        val credentials = listOf(
            ModelAuth.ApiKey("private-key"),
            ModelAuth.Bearer("private-token"),
            ModelAuth.AwsSigV4("private-id", "private-secret", "private-session"),
            ModelAuth.OpenAiCodexOAuth("private-access", "private-account"),
        )
        for (credential in credentials) {
            assertTrue("<redacted>" in credential.toString())
            val cfg = ModelClientConfig("openai", "m", auth = credential)
            assertFalse("private-" in credential.toString())
            assertFalse("private-" in cfg.toString())
            assertFalse("private-" in ModelClients.resolve(cfg).toString())
        }
    }

    @Test
    fun onlyExplicitCredentialsReachLocalOllama() {
        val env = mapOf("OLLAMA_API_KEY" to "cloud", "LOCAL_KEY" to "local-key")
        val cloud = ModelClientConfig("ollama", "m")
        assertEquals(ModelAuth.Bearer("cloud"), ModelClients.resolve(cloud, env::get).auth)
        for (host in listOf("127.0.0.1", "localhost", "[::1]")) {
            val local = cloud.copy(baseUrl = "http://$host:11434/v1")
            assertEquals(ModelAuth.None, ModelClients.resolve(local, env::get).auth)
            assertEquals(ModelAuth.None, ModelClients.resolve(local) { error("Unexpected env lookup") }.auth)
            val explicit = ModelAuth.Bearer("local-key")
            assertEquals(explicit, ModelClients.resolve(local.copy(auth = explicit), env::get).auth)
            assertEquals(explicit, ModelClients.resolve(local.copy(apiKeyEnv = "LOCAL_KEY"), env::get).auth)
            assertFalse(ModelClients.provider("ollama")!!.ownsUrl("https://$host"))
        }
    }

    @Test
    fun implicitKeysRequireApprovedHttpsOriginsBeforeReadingSecrets() {
        val rejected = listOf(
            "anthropic" to "http://api.anthropic.com/v1",
            "anthropic" to "http://api.anthropic.com:9000",
            "anthropic" to "https://api.anthropic.com:9000/v1",
            "anthropic" to "https://api.anthropic.com.example.com",
            "ollama" to "http://ollama.com/v1",
            "ollama" to "https://localhost.example.com/v1",
            "bedrock" to "https://other-service.amazonaws.com",
            "bedrock" to "https://bedrock-runtime.foo.bar.amazonaws.com",
            "bedrock" to "https://bedrock-runtime.us-west-2.amazonaws.com:8443",
            "google" to "https://aiplatform.googleapis.com",
            "vertex" to "https://storage.googleapis.com",
            "vertex" to "https://generativelanguage.googleapis.com",
            "vertex" to "https://evil.us-east1-aiplatform.googleapis.com",
            "dashscope" to "https://oss.aliyuncs.com",
            "azure" to "https://nested.demo.openai.azure.com",
            "codex" to "https://api.openai.com/v1",
        )
        for ((provider, url) in rejected) {
            assertFalse(ModelClients.provider(provider)!!.ownsUrl(url), url)
            assertFailsWith<IllegalStateException>(url) {
                ModelClients.resolve(ModelClientConfig(provider, "m", baseUrl = url, region = "us-west-2")) {
                    throw AssertionError("Credential lookup before origin validation")
                }
            }
        }
        val allowed = ModelClientConfig("anthropic", "m", baseUrl = "https://API.ANTHROPIC.COM:443/v1")
        assertEquals(ModelAuth.ApiKey("test"), ModelClients.resolve(allowed) { "test" }.auth)
        assertTrue(ModelClients.provider("dashscope")!!.ownsUrl("https://dashscope-intl.aliyuncs.com"))
    }

    @Test
    fun rejectsMalformedAuthorities() {
        for (authority in listOf(
            "api.openai.com:", "api.openai.com:+443", "api.openai.com:0", "[::1]:65536", "[api.openai.com]",
            "example.com\\@api.openai.com", "api.openai.com:443:443", "api..openai.com", "x@api.openai.com",
        )) {
            assertNull(extractValidatedHttpHost("https://$authority/v1"))
        }
    }

    @Test
    fun canonicalIdsSelectTheirProviderApiEndpointAndCredentialExactlyOnce() {
        val mappings = mapOf(
            ModelApi.OPENAI_COMPLETIONS to "openai",
            ModelApi.OPENAI_RESPONSES to "openai",
            ModelApi.ANTHROPIC_MESSAGES to "anthropic",
            ModelApi.GOOGLE_GENERATIVE_AI to "google",
            ModelApi.GOOGLE_VERTEX to "google-vertex",
            ModelApi.AZURE_OPENAI_RESPONSES to "azure",
            ModelApi.OPENAI_CODEX_RESPONSES to "openai-codex",
            ModelApi.MISTRAL_CONVERSATIONS to "mistral",
            ModelApi.BEDROCK_CONVERSE_STREAM to "amazon-bedrock",
        )
        assertEquals(ModelApi.KNOWN, mappings.keys)
        for ((api, providerId) in mappings) {
            val spec = ModelClients.provider(providerId)!!
            val cfg = ModelClientConfig(api, "m", vertexProject = "demo", region = "global".takeIf { api == ModelApi.GOOGLE_VERTEX })
            val names = mutableListOf<String>()
            val resolved = ModelClients.resolve(cfg) { name ->
                names += name
                if (name == spec.envVars.first()) "fixture" else null
            }
            assertEquals(api, resolved.api)
            assertEquals(spec, resolved.provider)
            assertTrue(spec.ownsUrl(resolved.baseUrl))
            assertEquals(names.distinct(), names)
            assertEquals(1, names.count { it == spec.envVars.first() })
            val expected = when (providerId) {
                "openai-codex" -> ModelAuth.OpenAiCodexOAuth("fixture")
                "google", "google-vertex", "anthropic", "azure" -> ModelAuth.ApiKey("fixture")
                else -> ModelAuth.Bearer("fixture")
            }
            assertEquals(expected, resolved.auth)
        }
    }
}
