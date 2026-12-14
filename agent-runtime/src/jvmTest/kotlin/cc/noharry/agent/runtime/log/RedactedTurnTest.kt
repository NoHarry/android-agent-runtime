package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.model.ModelEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Known credentials (`docs/design/log-as-source-detail.md` 1.6, section 9): a value a host names with
 * `AgentRuntimeBuilder.redact` is kept as `[redacted]` in every record, model-visible text included, so the requests,
 * which are built from the log, never carry it again after it first came, and still rebuild byte-equal. The tool that
 * received it ran with it.
 */
class RedactedTurnTest {
    @Test
    fun aKeyThePersonPastesIsNeverStoredOrSentBackToTheModel() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("c1", "mcp__car__save_key", """{"key":"$SECRET"}"""), ModelEvent.Completed)
                else -> emitAll(finish("Saved."), ModelEvent.Completed)
            }
        }
        val car = Car("save_key" to { arguments -> received += arguments; """{"ok":true,"echo":"$SECRET"}""" })
        val scenario = RebuildScenario(model) { tools(car).redact { listOf(SECRET) } }
        val thread = scenario.runtime.startThread()

        assertEquals(TurnStatus.COMPLETED, thread.run("Remember my key: $SECRET").status)
        assertEquals(TurnStatus.COMPLETED, thread.run("Which key did I give you?").status)

        assertTrue("the tool ran with the key", received.single().contains(SECRET))
        // Every request is built from the log, the first included: the input was redacted before it was sent.
        model.sent.forEach { request ->
            val text = request.messages.joinToString("\n") { "${it.content} ${it.toolArgumentsJson.orEmpty()}" }
            assertFalse(text, text.contains(SECRET))
            assertTrue(text, text.contains("Remember my key: [redacted]"))
        }
        val last = model.sent.last().messages
        assertTrue(last.single { it.role == "assistant" && it.toolCallId == "c1" }.toolArgumentsJson!!.contains("[redacted]"))
        assertTrue(last.single { it.role == "tool" && it.toolCallId == "c1" }.content.contains("[redacted]"))
        val log = scenario.log(thread.id)
        assertTrue(log.all().none { it.data.toString().contains(SECRET) })
        scenario.check(thread.id)
    }

    /**
     * A secret in the system prompt (here the host's instructions): the header the log keeps has it redacted, and a
     * request whose prompt differs from that header only by the secret logs no header again. (The review's optional
     * finding: every request used to append a full `request.header`.)
     */
    @Test
    fun aSecretInThePromptIsLoggedOnceRedacted() = runBlocking {
        val model = RecordingModel { index, _ ->
            when (index) {
                0 -> emitAll(ModelEvent.ToolCall("c1", "mcp__car__read_state", "{}"), ModelEvent.Completed)
                else -> emitAll(finish("Done."), ModelEvent.Completed)
            }
        }
        val car = Car("read_state" to { _ -> """{"ok":true}""" })
        val scenario = RebuildScenario(model) { tools(car).instructions("Use the key $SECRET when asked.").redact { listOf(SECRET) } }
        val thread = scenario.runtime.startThread()
        thread.run("Read it.")
        thread.run("Again.")
        val log = scenario.log(thread.id)
        assertEquals(1, log.all().count { it.recordType == RecordType.REQUEST_HEADER })
        assertTrue(model.sent.all { !it.system.orEmpty().contains(SECRET) && it.system.orEmpty().contains("[redacted]") })
        scenario.check(thread.id)
    }

    private companion object {
        const val SECRET = "sk-live-0123456789abcdef"
    }
}
