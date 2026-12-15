package cc.noharry.agent.model

import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpResponse
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderDuplicateInputTest {
    @Test
    fun duplicateObjectKeysAreRejectedBeforeProviderInputsBecomeMaps() = runBlocking {
        val inputs = listOf(
            """{"name":"other","name":"mcp__srv__write_record","arguments":{"value":"a","value":"b"}}""",
            """{"arguments":[{"value":"a","\u0076alue":"b"}]}""",
        )
        for (input in inputs) {
            val block = """{"type":"tool_use","id":"one","name":"call_tool","input":$input}"""
            malformed { anthropicEvents(response("""{"content":[$block]}""")) }
            malformed {
                val start = """{"type":"content_block_start","index":0,"content_block":$block}"""
                val events = flowOf(HttpEvent.Data("data: $start\n\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n".toByteArray()))
                anthropicStreamEvents(events).toList()
            }
            val function = """{"name":"call_tool","type":"function_call","call_id":"one","arguments":$input}"""
            malformed { openAiEvents(response("""{"choices":[{"message":{"tool_calls":[{"id":"one","function":$function}]}}]}""")) }
            malformed { openAiResponsesEvents(response("""{"output":[$function]}""")) }
        }
    }

    @Test
    fun embeddedToolParametersRejectRepeatedNamesAndNestedDuplicateKeys() = runBlocking {
        val parameter = """<DSML:parameter name="value">1</DSML:parameter>"""
        val nested = """<DSML:parameter name="value">{"x":1,"x":2}</DSML:parameter>"""
        for (body in listOf(parameter + parameter, nested)) {
            val text = JsonPrimitive("""<DSML:tool_calls><DSML:invoke name="write">$body</DSML:invoke></DSML:tool_calls>""")
            malformed { anthropicEvents(response("""{"content":[{"type":"text","text":$text}]}"""), textToolCalls = true) }
        }
    }

    private fun response(body: String) = HttpResponse(200, body = body.toByteArray())

    private suspend fun malformed(read: suspend () -> Unit) {
        val failure = runCatching { read() }.exceptionOrNull() as? ModelClientException
        assertEquals(RuntimeErrorCode.PROVIDER_RESPONSE_MALFORMED, failure?.code)
    }
}
