package cc.noharry.agent.models

import cc.noharry.agent.models.crypto.AwsSigV4Signer
import cc.noharry.agent.models.wire.BedrockConverseModelClient
import cc.noharry.agent.models.wire.BedrockEventStreamDecoder
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.transport.HttpRequest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BedrockConverseClientTest {
    private val response = """{"stopReason":"end_turn","output":{"message":{"content":[{"text":"ok"}]}}}""".encodeToByteArray()

    @Test
    fun signingRegionWinsOverEnvironmentAndConflictsFailBeforeLookup() = runTest {
        val auth = ModelAuth.AwsSigV4("id", "fixture", region = "eu-central-1")
        val config = ModelClientConfig("bedrock", "m", auth = auth, stream = false)
        val http = ModelTestTransport(response, false)
        val client = ModelClients.create(config, http) { error("unexpected lookup $it") }
        client.complete(ModelRequest(listOf(ModelMessage("user", "hi")))).toList()
        val request = http.captured.single()
        assertEquals("https://bedrock-runtime.eu-central-1.amazonaws.com/model/m/converse", request.url)
        assertTrue("/eu-central-1/bedrock/aws4_request" in request.headers.getValue("Authorization"))
        val conflict = assertFailsWith<IllegalArgumentException> {
            ModelClients.resolve(config.copy(region = "us-east-1")) { error("unexpected lookup $it") }
        }
        assertTrue(conflict.message.orEmpty().startsWith("Conflicting Bedrock regions"))
        val blank = config.copy(region = " ", auth = auth.copy(region = ""))
        assertEquals("us-west-2", ModelClients.resolve(blank, mapOf("AWS_REGION" to "us-west-2")::get).region)
    }

    @Test
    fun explicitSigningCredentialsAlsoUseTheResolvedRegion() {
        val auth = ModelAuth.AwsSigV4("id", "fixture")
        val cfg = ModelClientConfig("bedrock", "m", auth = auth, region = "eu-west-1")
        val resolved = ModelClients.resolve(cfg) { error("unneeded lookup") }
        assertEquals("https://bedrock-runtime.eu-west-1.amazonaws.com", resolved.baseUrl)
        assertEquals(auth.copy(region = "eu-west-1"), resolved.auth)
    }

    @Test
    fun regionIsResolvedOnceForBothBedrockUrlAndSigningScope() = runTest {
        val credentials = mapOf("AWS_ACCESS_KEY_ID" to "id", "AWS_SECRET_ACCESS_KEY" to "fixture")
        val default = credentials + ("AWS_DEFAULT_REGION" to "eu-west-1")
        val regional = default + ("AWS_REGION" to "us-west-2")
        val cases = listOf(
            Triple(default, null, "eu-west-1"),
            Triple(regional, null, "us-west-2"),
            Triple(regional, "ap-south-1", "ap-south-1"),
            Triple(credentials, null, "us-east-1"),
        )
        for ((env, region, expected) in cases) {
            val http = ModelTestTransport(response, false)
            val cfg = ModelClientConfig("bedrock", "m", region = region, stream = false)
            val lookups = mutableListOf<String>()
            val client = ModelClients.create(cfg, http) { name ->
                lookups += name
                env[name]
            }
            client.complete(ModelRequest(listOf(ModelMessage("user", "hi")))).toList()
            val req = http.captured.single()
            assertEquals("https://bedrock-runtime.$expected.amazonaws.com/model/m/converse", req.url)
            assertTrue("/$expected/bedrock/aws4_request" in req.headers.getValue("Authorization"))
            assertEquals(lookups.distinct(), lookups)
        }
    }

    @Test
    fun awsSigV4MatchesOfficialSha256AndSigningVector() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            AwsSigV4Signer.sha256Hex(ByteArray(0)),
        )
        assertEquals("20150830" to "20150830T123600Z", AwsSigV4Signer.formatAwsUtcTimestamps(1_440_938_160_000L))
        val signed = AwsSigV4Signer.sign(
            request = HttpRequest(
                method = "GET",
                url = "https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08",
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"),
            ),
            auth = ModelAuth.AwsSigV4(
                accessKeyId = "AKIDEXAMPLE",
                secretAccessKey = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY",
                region = "us-east-1",
            ),
            service = "iam",
            epochMillis = 1_440_938_160_000L,
        )
        assertEquals("20150830T123600Z", signed.headers["x-amz-date"])
        assertTrue(signed.headers["Authorization"]!!.startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/iam/aws4_request"))
    }

    @Test
    fun bedrockConverseStreamDecodesChunkedEventStreamWithSigV4Auth() = runTest {
        val transport = ModelTestTransport(sampleConverseStreamFrames())
        val client = BedrockConverseModelClient(
            model = "anthropic.claude-sonnet-4-5-20250929-v1:0",
            region = "us-west-2",
            auth = ModelAuth.AwsSigV4("AKIA_TEST", "SECRET_TEST", sessionToken = "TOK_1", region = "us-west-2"),
            stream = true,
            promptCaching = true,
            transport = transport,
            clockMillis = { 1_700_000_000_000L },
        )
        val events = client.complete(
            ModelRequest(
                system = "System prompt",
                messages = listOf(ModelMessage("user", "List dir")),
                tools = listOf(ModelTool("ls", """{"type":"object","properties":{"dir":{"type":"string"}}}""")),
            ),
        ).toList()

        val req = transport.captured.single()
        assertEquals(
            "https://bedrock-runtime.us-west-2.amazonaws.com/model/anthropic.claude-sonnet-4-5-20250929-v1%3A0/converse-stream",
            req.url,
        )
        assertTrue(req.headers["Authorization"]!!.startsWith("AWS4-HMAC-SHA256 Credential=AKIA_TEST/"))
        assertEquals("TOK_1", req.headers["x-amz-security-token"])
        assertTrue(req.body!!.decodeToString().contains("\"cachePoint\""))
        assertTrue(events.any { it is ModelEvent.ThinkingDelta && it.text == "thinking..." && it.signature == "rsig1" })
        assertTrue(events.any { it is ModelEvent.TextDelta && it.text == "Hello from Bedrock" })
        assertTrue(events.any { it is ModelEvent.ToolCall && it.id == "tu_1" && it.name == "ls" && it.argumentsJson.contains(".") })
        assertTrue(events.any { it is ModelEvent.UsageDelta && it.inputTokens == 200 && it.cacheReadTokens == 150 && it.cacheWriteTokens == 25 })
        assertEquals(ModelEvent.Completed, events.last())
    }

    private fun sampleConverseStreamFrames(): ByteArray =
        BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockDelta",
            """{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"thinking...","signature":"rsig1"}}}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockDelta",
            """{"contentBlockIndex":1,"delta":{"text":"Hello from Bedrock"}}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockStart",
            """{"contentBlockIndex":2,"start":{"toolUse":{"toolUseId":"tu_1","name":"ls"}}}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockDelta",
            """{"contentBlockIndex":2,"delta":{"toolUse":{"input":"{\"dir\":\".\"}"}}}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "contentBlockStop",
            """{"contentBlockIndex":2}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "messageStop",
            """{"stopReason":"tool_use"}""",
        ) + BedrockEventStreamDecoder.encodeTestFrame(
            "metadata",
            """{"usage":{"inputTokens":200,"outputTokens":40,"cacheReadInputTokens":150,"cacheWriteInputTokens":25}}""",
        )

    @Test
    fun bedrockSupportsBearerTokenViaRegistry() = runTest {
        val respJson = """{"stopReason":"end_turn","output":{"message":{"role":"assistant","content":[{"text":"Bearer ok"}]}},"usage":{"inputTokens":15,"outputTokens":5}}"""
        val transport = ModelTestTransport(respJson.encodeToByteArray(), false)
        val client = ModelClients.create(
            ModelClientConfig(providerId = "amazon-bedrock", model = "us.anthropic.claude-sonnet-4-5-v1:0", region = "eu-west-1", stream = false),
            transport = transport,
            envLookup = mapOf("AWS_BEARER_TOKEN_BEDROCK" to "br-tok-999")::get,
        )
        val events = client.complete(ModelRequest(messages = listOf(ModelMessage("user", "hi")))).toList()
        val req = transport.captured.single()
        assertEquals("Bearer br-tok-999", req.headers["Authorization"])
        assertTrue(req.url.startsWith("https://bedrock-runtime.eu-west-1.amazonaws.com/model/"))
        assertTrue(events.any { it is ModelEvent.TextDelta && it.text == "Bearer ok" })
    }

}
