package cc.noharry.agent.mcp

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpClientMessagesDefaultTest {
    @Test
    fun defaultsAreEnglishWithZeroHanCharacters() {
        val messages = sampleAllMessages(McpClientMessages.Default)
        assertNull(McpClientMessages.Default.httpProblem(200))
        assertNull(McpClientMessages.Default.httpProblem(204))
        messages.forEach { (label, text) ->
            assertTrue("$label must not be blank", text.isNotBlank())
            assertTrue(
                "$label must default to English without Han characters, got: $text",
                text.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN },
            )
        }
    }

    @Test
    fun everyMessageMethodIsReplaceableByHostImplementation() {
        val custom = customMessages()
        val defaults = sampleAllMessages(McpClientMessages.Default)
        val overridden = sampleAllMessages(custom)
        assertEquals(defaults.keys, overridden.keys)
        overridden.forEach { (label, text) ->
            assertTrue("$label must reflect host override, got: $text", text.startsWith("custom:"))
        }
        val declaredMethods = McpClientMessages::class.java.declaredMethods
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(EXPECTED_METHODS, declaredMethods)
    }

    private fun sampleAllMessages(m: McpClientMessages): Map<String, String> = linkedMapOf(
        "timedOut" to m.timedOut(30),
        "unreachable" to m.unreachable("refused"),
        "notJsonRpc" to m.notJsonRpc(),
        "initializeRefusedEmpty" to m.initializeRefused(""),
        "initializeRefusedHint" to m.initializeRefused("403"),
        "http401" to m.httpProblem(401).orEmpty(),
        "http403" to m.httpProblem(403).orEmpty(),
        "http404" to m.httpProblem(404).orEmpty(),
        "http405" to m.httpProblem(405).orEmpty(),
        "http406" to m.httpProblem(406).orEmpty(),
        "http415" to m.httpProblem(415).orEmpty(),
        "http500" to m.httpProblem(500).orEmpty(),
        "http418" to m.httpProblem(418).orEmpty(),
        "toolsListFailed" to m.toolsListFailed(502),
        "toolsListNotJson" to m.toolsListNotJson(),
        "toolsListError" to m.toolsListError("boom"),
        "toolsListCursorRepeated" to m.toolsListCursorRepeated(),
        "toolsListTooManyPages" to m.toolsListTooManyPages(10),
        "unknownOutcome" to m.unknownOutcome("eof"),
        "listingFailed" to m.listingFailed("prompts/list", "err"),
        "listingCursorRepeated" to m.listingCursorRepeated("prompts/list"),
        "listingTooManyPages" to m.listingTooManyPages("prompts/list", 10),
    )

    private fun customMessages(): McpClientMessages = object : McpClientMessages {
        override fun timedOut(seconds: Long) = "custom:timedOut:$seconds"
        override fun unreachable(detail: String) = "custom:unreachable:$detail"
        override fun notJsonRpc() = "custom:notJsonRpc"
        override fun initializeRefused(rawHint: String) = "custom:initializeRefused:$rawHint"
        override fun httpProblem(status: Int) = if (status in 200..299) null else "custom:http:$status"
        override fun toolsListFailed(statusCode: Int) = "custom:toolsListFailed:$statusCode"
        override fun toolsListNotJson() = "custom:toolsListNotJson"
        override fun toolsListError(message: String) = "custom:toolsListError:$message"
        override fun toolsListCursorRepeated() = "custom:toolsListCursorRepeated"
        override fun toolsListTooManyPages(maxPages: Int) = "custom:toolsListTooManyPages:$maxPages"
        override fun unknownOutcome(detail: String) = "custom:unknownOutcome:$detail"
        override fun listingFailed(method: String, detail: String) = "custom:listingFailed:$method:$detail"
        override fun listingCursorRepeated(method: String) = "custom:listingCursorRepeated:$method"
        override fun listingTooManyPages(method: String, maxPages: Int) = "custom:listingTooManyPages:$method:$maxPages"
    }

    private companion object {
        val EXPECTED_METHODS = setOf(
            "timedOut",
            "unreachable",
            "notJsonRpc",
            "initializeRefused",
            "httpProblem",
            "toolsListFailed",
            "toolsListNotJson",
            "toolsListError",
            "toolsListCursorRepeated",
            "toolsListTooManyPages",
            "unknownOutcome",
            "listingFailed",
            "listingCursorRepeated",
            "listingTooManyPages",
        )
    }
}
