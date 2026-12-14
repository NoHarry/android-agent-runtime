@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * One rule for text UTF-8 cannot carry (`docs/design/log-as-source-detail.md` 1.6, 2.1): the request that goes out is the
 * request the log records, a lone surrogate replaced by U+FFFD in both, and text cut to a length is cut between code points.
 */
class WellFormedTextTest {
    @Test
    fun aRequestWithoutALoneSurrogateGoesOutAsTheObjectPrepareReturned() {
        val prepared = request("天气晴😀").copy(system = "You help.")
        val client = Preparing { prepared }
        assertSame(prepared, ModelCalls.boundary(client, prepared.copy(system = null)))
        val clean = request("天气晴😀")
        assertSame(clean, ModelCalls.boundary(null, clean))
    }

    @Test
    fun aLoneSurrogateBecomesTheReplacementCharacterInTheRequestAndItsCanonicalBytes() {
        val wanted = request("太热了\uD83D", tool = "\uDE00{}").copy(system = "sys\uD83D")
        val sent = ModelCalls.boundary(null, wanted)
        assertEquals("太热了�", sent.messages.single().content)
        assertEquals("sys�", sent.system)
        assertEquals("�{}", sent.tools.single().schemaJson)
        val canonical = String(ModelRequestCodec.canonical(sent), Charsets.UTF_8)
        assertEquals("no '?' stands for a surrogate", false, canonical.contains("了?"))
        assertEquals(ModelRequestCodec.digest(sent), ModelRequestCodec.digest(ModelCalls.boundary(null, sent)))
    }

    @Test
    fun whatPrepareAddsIsMadeWellFormedToo() {
        val wanted = request("hi")
        val client = Preparing { it.copy(system = "note \uD83D") }
        val sent = ModelCalls.boundary(client, wanted)
        assertEquals("note �", sent.system)
        assertSame("the messages list stays the one the loop built", wanted.messages, sent.messages)
    }

    @Test
    fun aLoneSurrogateInTheInputIsReplacedBeforePrepareSeesIt() {
        var seen: ModelRequest? = null
        val wanted = request("a\uDC00b")
        val sent = ModelCalls.boundary(Preparing { seen = it; it }, wanted)
        assertEquals("a�b", checkNotNull(seen).messages.single().content)
        assertSame(seen, sent)
        assertNotSame(wanted, sent)
    }

    @Test
    fun prepareThatChangesTheMessagesStillFailsTheRun() {
        val client = Preparing { it.copy(messages = it.messages.toList()) }
        assertThrows(ModelClientContractException::class.java) { ModelCalls.boundary(client, request("hi")) }
    }

    @Test
    fun textIsCutBetweenCodePoints() {
        assertEquals("ab", "ab😀".takeWhole(3))
        assertEquals("ab😀", "ab😀c".takeWhole(4))
        assertEquals("天气", "天气晴".takeWhole(2))
        assertEquals("short", "short".takeWhole(10))
        assertEquals("", "😀".takeWhole(1))
        assertEquals("", "abc".takeWhole(0))
    }

    private fun request(text: String, tool: String = "{}") =
        ModelRequest(messages = listOf(ModelMessage("user", text)), tools = listOf(ModelTool("weather", tool)))

    private class Preparing(private val prepare: (ModelRequest) -> ModelRequest) : ModelClient {
        override fun prepare(request: ModelRequest): ModelRequest = prepare.invoke(request)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = emptyFlow()
    }
}
