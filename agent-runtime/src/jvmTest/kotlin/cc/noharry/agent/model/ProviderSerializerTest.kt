@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.model

import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The provider serialisers are pure functions of the request and the client's configuration
 * (`docs/design/log-as-source-detail.md` 2.1, 10.1): an equal request on an equal client gives the same bytes, and what
 * the client adds that the request does not show is in its wire profile, which changes whenever those bytes change for
 * another configuration.
 */
class ProviderSerializerTest {
    @Test
    fun anEqualRequestOnAnEqualClientGivesTheSameBytes() = runBlocking {
        for ((name, client) in clients()) {
            val first = body(client(Capture()), request())
            val again = body(client(Capture()), copyOf(request()))
            assertArrayEquals(name, first, again)
            assertArrayEquals("$name again", first, body(client(Capture()), request()))
        }
    }

    @Test
    fun theWireProfileChangesWheneverTheConfigurationChangesTheBytes() = runBlocking {
        val configurations = clients()
        val seen = HashMap<String, Pair<String, ByteArray>>()
        for ((name, client) in configurations) {
            val capture = Capture()
            val built = client(capture)
            val bytes = body(built, request())
            val profile = built.wireProfile(request())
            seen[profile]?.let { (other, otherBytes) ->
                assertArrayEquals("$name and $other share the profile $profile but not the bytes", otherBytes, bytes)
            }
            seen[profile] = name to bytes
        }
        assertEquals("every configuration here sends other bytes", configurations.size, seen.size)
    }

    @Test
    fun theProfileNamesTheModelTheRequestSends() {
        val client = OpenAiModelClient({ "key" }, model = "default-model", transport = Capture())
        assertEquals("openai-chat model=default-model max_tokens=none search=off stream=false variant={}", client.wireProfile(ModelRequest(emptyList())))
        val chosen = client.wireProfile(ModelRequest(emptyList(), modelRef = ModelRef("openai", "deepseek-chat")))
        assertNotEquals(client.wireProfile(ModelRequest(emptyList())), chosen)
        assertEquals(
            "anthropic model=claude-x max_tokens=16000 search=off cache=false stream=true variant={}",
            AnthropicModelClient({ "key" }, model = "claude-x", baseUrl = "https://relay.example/v1", stream = true, transport = Capture())
                .wireProfile(ModelRequest(emptyList())),
        )
    }

    /**
     * What a request's model variant makes the client send depends on the SDK's registry, not on the request: the profile
     * carries those fields as the body sends them, so a registry that maps a variant otherwise is a logged header change.
     */
    @Test
    fun theProfileCarriesWhatTheVariantSends() = runBlocking {
        val relay = "https://relay.example/v1"
        fun case(model: ModelRef, fields: List<String>, isDefault: Boolean = false, build: (Capture) -> ModelClient) =
            Capture().let { capture -> Case(build(capture).also { captures[it] = capture }, model, fields, isDefault) }
        val cases = listOf(
            case(ModelRef("deepseek", "deepseek-chat", "high"), listOf("thinking", "reasoning_effort")) { OpenAiModelClient({ "key" }, "deepseek-chat", relay, transport = it) },
            case(ModelRef("deepseek", "deepseek-chat", "none"), listOf("thinking"), isDefault = true) { OpenAiModelClient({ "key" }, "deepseek-chat", relay, transport = it) },
            case(ModelRef("openai", "gpt-5", "high"), listOf("reasoning")) { OpenAiModelClient({ "key" }, "gpt-5", relay, endpoint = "responses", transport = it) },
            case(ModelRef("anthropic", "claude-opus-4-7", "max"), listOf("thinking", "output_config")) { AnthropicModelClient({ "key" }, "claude-opus-4-7", relay, transport = it) },
            case(ModelRef("anthropic", "claude-sonnet-4-5", "high"), listOf("thinking")) { AnthropicModelClient({ "key" }, "claude-sonnet-4-5", relay, transport = it) },
        )
        for ((client, model, fields, isDefault) in cases) {
            val request = ModelRequest(listOf(ModelMessage("user", "hi")), modelRef = model)
            val body = Json.parseToJsonElement(String(body(client, request))) as JsonObject
            val variant = Json.parseToJsonElement(client.wireProfile(request).substringAfter(" variant=")) as JsonObject
            assertEquals("$model", JsonObject(body.filterKeys { it in fields }), variant)
            assertEquals("$model sends them", fields.toSet(), variant.keys)
            val plain = client.wireProfile(request.copy(modelRef = model.copy(variant = null)))
            if (!isDefault) assertNotEquals("$model without its variant", client.wireProfile(request), plain)
        }
    }

    private data class Case(val client: ModelClient, val model: ModelRef, val fields: List<String>, val isDefault: Boolean)

    /** The bytes [client] sends for [request]. */
    private suspend fun body(client: ModelClient, request: ModelRequest): ByteArray {
        runCatching { client.complete(client.prepare(request)).toList() }
        val capture = captures.getValue(client)
        return checkNotNull(capture.sent.single().body)
    }

    private val captures = HashMap<ModelClient, Capture>()

    /** The configurations, each a client built on a transport that keeps what it is sent. */
    private fun clients(): List<Pair<String, (Capture) -> ModelClient>> {
        fun open(name: String, build: (Capture) -> ModelClient) = name to { capture: Capture -> build(capture).also { captures[it] = capture } }
        val openAi = "https://api.openai.com/v1"
        val relay = "https://relay.example/v1"
        return listOf(
            open("chat") { OpenAiModelClient({ "key" }, "gpt-x", relay, transport = it) },
            open("chat stream") { OpenAiModelClient({ "key" }, "gpt-x", relay, stream = true, transport = it) },
            open("chat limit") { OpenAiModelClient({ "key" }, "gpt-x", relay, transport = it, maxOutputTokens = 900) },
            open("chat limit at openai") { OpenAiModelClient({ "key" }, "gpt-x", openAi, transport = it, maxOutputTokens = 900) },
            open("chat search") { OpenAiModelClient({ "key" }, "gpt-x", relay, serverSideSearch = true, transport = it) },
            open("responses") { OpenAiModelClient({ "key" }, "gpt-x", relay, endpoint = "responses", transport = it) },
            open("responses search") {
                OpenAiModelClient({ "key" }, "gpt-x", relay, endpoint = "responses", serverSideSearch = true, transport = it)
            },
            open("responses limit") { OpenAiModelClient({ "key" }, "gpt-x", relay, endpoint = "responses", transport = it, maxOutputTokens = 700) },
            open("anthropic") { AnthropicModelClient({ "key" }, "claude-x", relay, serverSideSearch = false, transport = it) },
            open("anthropic search") { AnthropicModelClient({ "key" }, "claude-x", relay, serverSideSearch = true, transport = it) },
            open("anthropic cache") { AnthropicModelClient({ "key" }, "claude-x", relay, serverSideSearch = false, transport = it, promptCaching = true) },
            open("anthropic limit") { AnthropicModelClient({ "key" }, "claude-x", relay, serverSideSearch = false, transport = it, maxOutputTokens = 1200) },
            open("anthropic stream") { AnthropicModelClient({ "key" }, "claude-x", relay, stream = true, serverSideSearch = false, transport = it) },
        )
    }

    /** A request with every field set: images, a signed call with reasoning and words, a deferred tool, a tool change. */
    private fun request(): ModelRequest = ModelRequest(
        messages = listOf(
            ModelMessage("user", "What is this?", images = listOf(ModelImage(bytes(1), "image/png", "photo.png"))),
            ModelMessage(
                "assistant", "", toolCallId = "c1", toolName = "look", toolArgumentsJson = """{ "at": "door" }""",
                thinkingSignature = "sig", reasoningContent = "Look first.", assistantText = "Looking.",
            ),
            ModelMessage("tool", """{"ok":true}""", images = listOf(ModelImage(bytes(2), "image/jpeg", "door.jpg", "low")), toolCallId = "c1", toolName = "look"),
            ModelMessage("system", "", toolAdditions = listOf("mcp__car__seat")),
            ModelMessage("assistant", "A door."),
        ),
        tools = listOf(
            ModelTool("look", """{"type":"object","properties":{"at":{"type":"string"}}}""", description = "Looks at a place."),
            ModelTool("mcp__car__seat", """{"type":"object"}""", deferred = true),
        ),
        system = "You help.\n\nContext: parked.",
        modelRef = ModelRef("provider", "gpt-x", "high"),
        promptCacheKey = "agent-runtime:thread",
        toolChoice = "auto",
    )

    /** [request] as the log gives it back: equal values, none of the same objects. */
    private fun copyOf(request: ModelRequest): ModelRequest = request.copy(
        messages = request.messages.map { message ->
            LoggedMessage.of(message, LoggedImage::describe).toModelMessage { image ->
                val original = message.images.first { it.sourcePath == image.sourcePath }
                ModelImage(original.bytes.copyOf(), image.mediaType, image.sourcePath, image.detail)
            }
        },
        tools = request.tools.map { it.copy() },
    )

    private fun bytes(seed: Int) = ByteArray(32) { (it * seed).toByte() }

    /** Keeps what it is sent and fails the call, so nothing is parsed. */
    private class Capture : HttpTransport {
        val sent = mutableListOf<HttpRequest>()

        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            sent += request
            throw IOException("captured")
        }

        override suspend fun execute(request: HttpRequest): HttpResponse {
            sent += request
            throw IOException("captured")
        }
    }
}
