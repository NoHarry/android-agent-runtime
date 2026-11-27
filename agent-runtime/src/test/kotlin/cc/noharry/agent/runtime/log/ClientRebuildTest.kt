@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.model.openAiRequest
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A real OpenAI-compatible client in the loop (`docs/design/log-as-source-detail.md` 2.1, 2.2, 2.5): each request
 * rebuilds byte-equal from the log, the header's `wire` is the client's profile of it, a turn on another model variant
 * is a logged header change, and the body the client sent is the body its serialiser makes of the rebuilt request.
 */
class ClientRebuildTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Test
    fun anOpenAiCompatibleClientsRequestsRebuildAndItsBodiesAreTheOnesTheLogGives() = runBlocking {
        val transport = Answering()
        val client = OpenAiModelClient({ KEY }, MODEL, BASE_URL, transport = transport)
        val model = Delegating(client)
        val scenario = RebuildScenario(model)
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("你好").status)
        val thinking = ModelRef("deepseek", MODEL, "high")
        assertEquals(TurnStatus.COMPLETED, thread.run("想一想", TurnOptions(model = thinking)).status)

        val log = scenario.log(thread.id)
        val records = log.all()
        val rebuilt = RequestRebuild.rebuildAll(records, log.blobSource).map { it.second }
        var wire: String? = null
        val wires = ArrayList<String>()
        records.forEach { record ->
            when (val payload = record.payload()) {
                is RequestHeaderRecord -> wire = payload.wire
                is ModelRequestRecord -> if (payload.purpose == RequestPurpose.TURN) wires += checkNotNull(wire)
                else -> Unit
            }
        }
        assertEquals(rebuilt.map(client::wireProfile), wires)
        assertNotEquals("the variant is a header change", wires.first(), wires.last())
        assertEquals(transport.bodies.size, rebuilt.size)
        rebuilt.forEachIndexed { index, request ->
            val body = openAiRequest(KEY, BASE_URL, request.modelRef?.modelId ?: MODEL, request).body
            assertArrayEquals("body $index", transport.bodies[index], body)
        }
        scenario.check(thread.id)
    }

    /** [client] as the loop reaches it, keeping each request `complete` receives. */
    private class Delegating(private val client: ModelClient) : RecordingModel({ _, request -> client.complete(request).collect { emit(it) } }) {
        override fun prepare(request: ModelRequest): ModelRequest = client.prepare(request)

        override fun wireProfile(request: ModelRequest): String = client.wireProfile(request)
    }

    /** Answers every request with a finish call and keeps the body it was sent. */
    private class Answering : HttpTransport {
        val bodies = ArrayList<ByteArray>()

        override fun stream(request: HttpRequest): Flow<HttpEvent> = emptyFlow()

        override suspend fun execute(request: HttpRequest): HttpResponse {
            synchronized(bodies) { bodies += checkNotNull(request.body) }
            return HttpResponse(200, body = FINISH.toByteArray())
        }
    }

    private companion object {
        const val KEY = "test-key"
        const val MODEL = "deepseek-chat"
        const val BASE_URL = "https://relay.example/v1"
        const val FINISH = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"f1","type":"function",""" +
            """"function":{"name":"finish","arguments":"{\"response\":\"Done.\",\"outcome\":\"success\"}"}}]}}],""" +
            """"usage":{"prompt_tokens":10,"completion_tokens":2}}"""
    }
}
