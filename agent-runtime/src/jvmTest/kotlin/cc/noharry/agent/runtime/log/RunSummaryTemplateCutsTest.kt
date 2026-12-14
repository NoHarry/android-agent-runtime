package cc.noharry.agent.runtime.log

import cc.noharry.agent.kernel.core.context.HistoryCompactor
import cc.noharry.agent.spi.model.ModelMessage
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The frozen run summary against the run compactor where text is cut and counted (`docs/design/log-as-source-detail.md`
 * 2.3): an emoji on each of its cuts (the 1,500-character preview, the 200-character folded preview, the 24,000-character
 * source) and a lone surrogate in a folded result's bytes. The compactor works on the loop's text and the request it
 * sends goes through the boundary; the template works on the log's nodes, which hold the text well formed. Both must be
 * the same request.
 */
class RunSummaryTemplateCutsTest {
    private val call = { id: String, name: String -> ModelMessage("assistant", "", toolCallId = id, toolName = name, toolArgumentsJson = """{"path":"$id"}""") }
    private val result = { id: String, name: String, content: String -> ModelMessage("tool", content, toolCallId = id, toolName = name) }

    /** Review q1: a long Chinese result with an emoji on the 1,500th character of its preview. */
    @Test
    fun anEmojiOnThePreviewCut() {
        val prefix = "{\"ok\":true,\"text\":\""
        val text = prefix + "冷".repeat(1_499 - prefix.length) + "😀" + "风".repeat(200) + "\"}"
        assertRebuilds(listOf(ModelMessage("user", "看看天气"), call("c1", "weather"), result("c1", "weather", text)))
    }

    /** An emoji on the 200th character of a folded read-only result's preview. */
    @Test
    fun anEmojiOnTheFoldedPreviewCut() {
        val folded = "x".repeat(199) + "😀" + "y".repeat(3_000)
        assertRebuilds(
            listOf(
                ModelMessage("user", "read them"),
                call("a", "read_file"), result("a", "read_file", folded),
                call("b", "read_file"), result("b", "read_file", "the newest"),
            ),
        )
    }

    /** Review q1b: results of emoji, at alignments that put one on the 24,000th character of the source. */
    @Test
    fun anEmojiOnTheSourceCut() {
        val lengths = (0..40).map { pad ->
            val messages = ArrayList<ModelMessage>()
            messages += ModelMessage("user", "看看天气")
            var i = 0
            while (messages.sumOf { it.content.length } < 40_000) {
                val id = "c$i" + "x".repeat(pad)
                messages += call(id, "weather")
                messages += result(id, "weather", "😀".repeat(700) + "x$i")
                i++
            }
            assertRebuilds(messages)
            RunSummaryTemplate.request(messages).messages.single().content.length
        }
        assertTrue("an emoji was on the cut in one of $lengths", 23_999 in lengths)
    }

    /** Review q1c: a folded result holding a lone surrogate counts the bytes of the text the log keeps. */
    @Test
    fun aLoneSurrogateInAFoldedResultCountsAsTheLogKeepsIt() {
        assertRebuilds(
            listOf(
                ModelMessage("user", "read them"),
                call("a", "read_file"), result("a", "read_file", "line of the file\n".repeat(60) + "半个\uD83D"),
                call("b", "read_file"), result("b", "read_file", "line of the file\n".repeat(60)),
            ),
        )
    }

    /** The compactor's request, as the boundary sends it, equals the template's on the same messages as the log keeps them. */
    private fun assertRebuilds(loop: List<ModelMessage>) {
        val logged = loop.map { it.copy(content = wellFormed(it.content)) }
        assertSameRequest(ModelCalls.boundary(null, HistoryCompactor.summaryRequest(loop)), RunSummaryTemplate.request(logged))
    }
}
