package cc.noharry.agent.models

import cc.noharry.agent.models.wire.GoogleGenerativeAiModelClient
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalAgentRuntimeApi::class)
class GoogleWireClientTest {
    @Test
    fun vertexEnvironmentKeyUsesGoogleApiKeyHeaderAndPublisherPath() = runTest {
        val env = mapOf("GOOGLE_CLOUD_API_KEY" to "fixture", "GOOGLE_CLOUD_PROJECT" to "demo", "GOOGLE_CLOUD_LOCATION" to "us-east1")
        val cfg = ModelClientConfig("vertex", "m", stream = false)
        assertEquals(ModelAuth.ApiKey("fixture"), ModelClients.resolve(cfg, env::get).auth)
        val http = ModelTestTransport("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"ok"}]}}]}""".encodeToByteArray(), false)
        ModelClients.create(cfg, http, env::get).complete(ModelRequest(listOf(ModelMessage("user", "hi")))).toList()
        val req = http.captured.single()
        assertEquals(
            "https://us-east1-aiplatform.googleapis.com/v1/projects/demo/locations/us-east1/publishers/google/models/m:generateContent",
            req.url,
        )
        assertEquals("fixture", req.headers["x-goog-api-key"])
        assertFalse("Authorization" in req.headers)
    }

    @Test
    fun invalidVertexPathsAndLocationsAreRejectedBeforeSending() {
        val cfg = ModelClientConfig("vertex", "m", auth = ModelAuth.ApiKey("fixture"))
        val base = "https://aiplatform.googleapis.com/v1"
        val valid = "$base/projects/p1/locations/global/publishers/google"
        for (url in listOf(
            base, "$base/projects/p1/locations/global", "$valid/models/m", "$valid?key=x", "$base?next=/v1/publishers/google",
            "$base/projects/../locations/global/publishers/google", "$base/projects/p/locations/us-east1/publishers/google",
        )) {
            assertFailsWith<IllegalArgumentException> { ModelClients.resolve(cfg.copy(baseUrl = url)) }
        }
        assertEquals(valid, ModelClients.resolve(cfg.copy(baseUrl = "$valid/")).baseUrl)
        val regional = GoogleGenerativeAiModelClient.vertexBaseUrl("demo", "us-east1")
        assertEquals("us-east1", ModelClients.resolve(cfg.copy(baseUrl = regional)) { error("unneeded lookup") }.region)
        assertFailsWith<IllegalArgumentException> { GoogleGenerativeAiModelClient.vertexBaseUrl("../p", "global") }
        assertFailsWith<IllegalArgumentException> { GoogleGenerativeAiModelClient.vertexBaseUrl("p1", "us-east1.attacker") }
    }

    @Test
    fun twoRoundsReplayEachSignatureOnceOnTheCorrectPartAndPairBothResults() {
        val client = GoogleGenerativeAiModelClient("m", auth = ModelAuth.None)
        val history = listOf(
            ModelMessage("user", "look up and sum"),
            ModelMessage("assistant", "", toolCallId = "a", toolName = "lookup", toolArgumentsJson = "{}",
                thinkingSignature = "first", reasoningContent = "  ", assistantText = "looking"),
            ModelMessage("tool", """{"value":7}""", toolCallId = "a"),
            ModelMessage("assistant", "", toolCallId = "b", toolName = "sum", toolArgumentsJson = """{"n":7}""",
                thinkingSignature = "second", reasoningContent = "compute"),
            ModelMessage("tool", "14", toolCallId = "b"),
            ModelMessage("assistant", "14"),
            ModelMessage("user", "check it"),
        )
        val contents = client.encodeRequestBody(ModelRequest(history)).getValue("contents").jsonArray
        fun parts(index: Int) = contents[index].jsonObject.getValue("parts").jsonArray.map { it.jsonObject }
        val first = parts(1)
        assertEquals(2, first.size)
        assertEquals("looking", first[0].getValue("text").jsonPrimitive.content)
        assertTrue("functionCall" in first[1])
        assertEquals("first", first[1].getValue("thoughtSignature").jsonPrimitive.content)
        val second = parts(3)
        assertEquals(2, second.size)
        assertEquals("true", second[0].getValue("thought").jsonPrimitive.content)
        assertEquals("second", second[0].getValue("thoughtSignature").jsonPrimitive.content)
        assertTrue("functionCall" in second[1])
        assertEquals(2, contents.indices.flatMap(::parts).count { "thoughtSignature" in it })
        for ((i, name) in listOf(2 to "lookup", 4 to "sum")) {
            val fn = parts(i).single().getValue("functionResponse").jsonObject
            assertEquals(name, fn.getValue("name").jsonPrimitive.content)
        }
        assertEquals("14", parts(5).single().getValue("text").jsonPrimitive.content)
        assertEquals("check it", parts(6).single().getValue("text").jsonPrimitive.content)
    }

    @Test
    fun geminiStreamsThinkingSignatureToolCallsAndUsageOverNativeSse() = runTest {
        val sseBody = listOf(
            """data: {"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"plan","thoughtSignature":"sig_abc"}]}}]}""",
            "",
            """data: {"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Calling tool"},{"functionCall":{"name":"read_file","args":{"path":"a.txt"}}}]}}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":30,"thoughtsTokenCount":12,"cachedContentTokenCount":80}}""",
            "",
        ).joinToString("\n")
        val transport = ModelTestTransport(sseBody.encodeToByteArray(), supportsStreaming = true)
        val client = ModelClients.create(
            ModelClientConfig(providerId = "google", model = "gemini-3.8-flash", stream = true),
            transport = transport,
            envLookup = mapOf("GEMINI_API_KEY" to "gm-key-123")::get,
        )
        val events = client.complete(
            ModelRequest(
                system = "Be concise.",
                messages = listOf(ModelMessage("user", "Read a.txt")),
                tools = listOf(ModelTool("read_file", """{"type":"object","properties":{"path":{"type":"string"}},"additionalProperties":false}""", description = "Reads a file")),
            ),
        ).toList()

        val req = transport.captured.single()
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:streamGenerateContent?alt=sse", req.url)
        assertEquals("gm-key-123", req.headers["x-goog-api-key"])
        val body = MODELS_JSON.parseToJsonElement(req.body!!.decodeToString()) as JsonObject
        val params = body["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject["parameters"]!!.jsonObject
        assertTrue(!params.containsKey("additionalProperties"))
        assertTrue(events.any { it is ModelEvent.ThinkingDelta && it.text == "plan" && it.signature == "sig_abc" })
        assertTrue(events.any { it is ModelEvent.TextDelta && it.text == "Calling tool" })
        assertTrue(events.any { it is ModelEvent.ToolCall && it.name == "read_file" && it.argumentsJson.contains("a.txt") })
        assertTrue(events.any { it is ModelEvent.UsageDelta && it.inputTokens == 120 && it.cacheReadTokens == 80 && it.reasoningTokens == 12 })
        assertEquals(ModelEvent.Completed, events.last())
    }

    @Test
    fun vertexAiBuildsRegionalAndGlobalUrlsWithBearerAuthAndReplaysThoughtSignature() = runTest {
        val jsonBody = """{"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"text":"Vertex ok"}]}}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":5}}"""
        val transport = ModelTestTransport(jsonBody.encodeToByteArray(), supportsStreaming = false)
        val client = ModelClients.create(
            ModelClientConfig(
                providerId = "google-vertex",
                model = "gemini-3.8-flash",
                stream = false,
                vertexProject = "demo-proj",
                vertexLocation = "us-central1",
                auth = ModelAuth.Bearer("ya29.vertex-token"),
            ),
            transport = transport,
        )
        val events = client.complete(
            ModelRequest(
                messages = listOf(
                    ModelMessage("user", "Hi"),
                    ModelMessage("assistant", "", toolCallId = "c1", toolName = "ping", toolArgumentsJson = """{"x":1}""", reasoningContent = "think", thinkingSignature = "sig_prev"),
                    ModelMessage("tool", """{"ok":true}""", toolCallId = "c1", toolName = "ping"),
                ),
            ),
        ).toList()

        val req = transport.captured.single()
        assertEquals(
            "https://us-central1-aiplatform.googleapis.com/v1/projects/demo-proj/locations/us-central1/publishers/google/models/gemini-3.8-flash:generateContent",
            req.url,
        )
        assertEquals("Bearer ya29.vertex-token", req.headers["Authorization"])
        assertFalse("x-goog-api-key" in req.headers)
        assertTrue(req.body!!.decodeToString().contains("\"thoughtSignature\":\"sig_prev\""))
        assertTrue(events.any { it is ModelEvent.TextDelta && it.text == "Vertex ok" })
        assertEquals(
            "https://aiplatform.googleapis.com/v1/projects/p1/locations/global/publishers/google",
            GoogleGenerativeAiModelClient.vertexBaseUrl("p1", "global"),
        )
    }

    @Test
    fun geminiPairsFunctionResponseWithOriginalCallNameWhenToolMessageCarriesCanonicalName() {
        val client = GoogleGenerativeAiModelClient("m", auth = ModelAuth.None)
        val history = listOf(
            ModelMessage("user", "run wrapped tool"),
            ModelMessage("assistant", "", toolCallId = "c1", toolName = "call_tool", toolArgumentsJson = """{"name":"mcp__desktop_exec__exec_command"}"""),
            ModelMessage("tool", """{"ok":true}""", toolCallId = "c1", toolName = "mcp__desktop_exec__exec_command"),
            ModelMessage("assistant", "", toolCallId = "c2", toolName = "apply_patch", toolArgumentsJson = """{"patch":"..."}"""),
            ModelMessage("tool", """{"ok":true}""", toolCallId = "c2", toolName = "mcp__desktop_patch__apply_patch"),
        )
        val contents = client.encodeRequestBody(ModelRequest(history)).getValue("contents").jsonArray
        val resp1 = contents[2].jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("functionResponse").jsonObject
        val resp2 = contents[4].jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("functionResponse").jsonObject
        assertEquals("call_tool", resp1.getValue("name").jsonPrimitive.content)
        assertEquals("apply_patch", resp2.getValue("name").jsonPrimitive.content)
    }

}
