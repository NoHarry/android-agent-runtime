package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.sha256Hex
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The canonical request form and its digest (`docs/design/log-as-source-detail.md` 2.1). */
class ModelRequestCodecTest {
    private val pixels = byteArrayOf(1, 2, 3)
    private val image = ModelImage(pixels, "image/png", "/s.png")

    private val request = ModelRequest(
        messages = listOf(
            ModelMessage("user", "Hi \"there\"\n中文", images = listOf(image)),
            ModelMessage(
                "assistant", "", toolCallId = "call_1", toolName = "read", toolArgumentsJson = """{"p":1}""",
                thinkingSignature = "sig", toolAdditions = listOf("web"), assistantText = "Looking.", reasoningContent = "why",
            ),
            ModelMessage("tool", "result", toolCallId = "call_1", toolName = "read"),
        ),
        tools = listOf(ModelTool("read", """{"type":"object"}""", deferred = true, description = "Reads.")),
        system = "Be brief.",
        modelRef = ModelRef("p", "m"),
        promptCacheKey = "k",
        toolChoice = "auto",
    )

    @Test
    fun theCanonicalFormIsTheRequestsFieldsInOrder() {
        val sha = sha256Hex(pixels)
        val expected = """{"system":"Be brief.","model":{"provider":"p","model":"m"},"cacheKey":"k","toolChoice":"auto",""" +
            """"tools":[{"name":"read","schema":"{\"type\":\"object\"}","description":"Reads.","deferred":true}],""" +
            """"messages":[{"role":"user","content":"Hi \"there\"\n中文","images":[{"sha256":"$sha","mediaType":"image/png",""" +
            """"bytes":3,"sourcePath":"/s.png","detail":"auto"}]},{"role":"assistant","content":"","toolCallId":"call_1",""" +
            """"toolName":"read","args":"{\"p\":1}","signature":"sig","reasoning":"why","said":"Looking.","additions":["web"]},""" +
            """{"role":"tool","content":"result","toolCallId":"call_1","toolName":"read"}]}"""

        assertEquals(expected, String(ModelRequestCodec.canonical(request), Charsets.UTF_8))
        assertEquals("""{"tools":[],"messages":[]}""", String(ModelRequestCodec.canonical(ModelRequest(emptyList())), Charsets.UTF_8))
    }

    @Test
    fun theDigestIsTheSha256OfTheCanonicalBytes() {
        val digest = ModelRequestCodec.digest(request)

        assertEquals("sha256:" + sha256Hex(ModelRequestCodec.canonical(request)), digest)
        assertEquals(digest, ModelRequestCodec.digest(request.copy(messages = request.messages.map { it.copy(images = it.images.map(::copied)) })))
    }

    @Test
    fun requestsThatDifferInAnyValueHaveDifferentDigests() {
        val assistant = request.messages[1]
        val variants = listOf(
            request,
            request.copy(system = null),
            request.copy(system = ""),
            request.copy(modelRef = ModelRef("p", "m", "high")),
            request.copy(modelRef = null),
            request.copy(promptCacheKey = null),
            request.copy(toolChoice = "none"),
            request.copy(tools = emptyList()),
            request.copy(tools = listOf(request.tools[0].copy(deferred = false))),
            request.copy(tools = listOf(request.tools[0].copy(description = ""))),
            request.copy(tools = listOf(request.tools[0].copy(schemaJson = """{"type": "object"}"""))),
            request.copy(messages = request.messages.reversed()),
            withAssistant(assistant.copy(toolCallId = null)),
            withAssistant(assistant.copy(toolCallId = "")),
            withAssistant(assistant.copy(toolArgumentsJson = null)),
            withAssistant(assistant.copy(thinkingSignature = "")),
            withAssistant(assistant.copy(reasoningContent = null)),
            withAssistant(assistant.copy(reasoningContent = "")),
            withAssistant(assistant.copy(assistantText = "")),
            withAssistant(assistant.copy(toolAdditions = emptyList())),
            withAssistant(assistant.copy(role = "user")),
            request.copy(messages = listOf(request.messages[0].copy(images = listOf(image.copy(detail = "low"))))),
            request.copy(messages = listOf(request.messages[0].copy(images = listOf(ModelImage(byteArrayOf(1, 2, 4), "image/png", "/s.png"))))),
            request.copy(messages = listOf(request.messages[0].copy(images = emptyList()))),
        )

        assertEquals(variants.size, variants.map(ModelRequestCodec::digest).toSet().size)
    }

    @Test
    fun aCanonicalMessageIsTheMOfAMessageRecordWithItsValuesInline() {
        val canonical = kotlinx.serialization.json.Json.parseToJsonElement(String(ModelRequestCodec.canonical(request))).jsonObject
        val messages = canonical["messages"] as JsonArray

        request.messages.forEachIndexed { index, message ->
            val record = MessageRecord(MessageOrigin.ROUND, LoggedMessage.of(message, LoggedImage::describe))
            assertEquals(messages[index], (RecordCodecs.encode(record)["m"] as JsonObject))
        }
    }

    @Test
    fun theCanonicalFormReadsBack() {
        val form = ModelRequestCodec.canonicalForm(request)
        val json = kotlinx.serialization.json.Json.parseToJsonElement(String(ModelRequestCodec.canonical(request))).jsonObject

        assertEquals(form, CanonicalRequest.decode(json))
        assertEquals(request.tools, form.tools.map(LoggedTool::toModelTool))
    }

    @Test
    fun aRequestRebuiltFromItsLoggedMessagesHasTheSameDigest() {
        val stored = request.messages.map { LoggedMessage.of(it, LoggedImage::describe) }
        val blobs = BlobSource { sha -> pixels.takeIf { sha256Hex(it) == sha } }

        val rebuilt = request.copy(messages = stored.map { logged -> logged.toModelMessage { it.toModelImage(blobs) } })

        assertEquals(ModelRequestCodec.digest(request), ModelRequestCodec.digest(rebuilt))
    }

    private fun withAssistant(message: ModelMessage) = request.copy(messages = listOf(request.messages[0], message, request.messages[2]))

    private fun copied(image: ModelImage) = image.copy(bytes = image.bytes.copyOf())
}
