@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.tools

import cc.noharry.agent.kernel.core.context.CHECKPOINT_PREAMBLE
import cc.noharry.agent.kernel.core.loop.RuntimeActionDescriptor
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredToolsTest {
    private val activated = listOf("mcp__car__set_temp", "mcp__car__seat_heat", "mcp__ui__show_card").map { name ->
        ToolActivationRecord(toolName = name, schemaJson = """{"type":"object"}""", metadata = ToolActivationMetadata(), description = name)
    }

    @Test fun onlyToolsWhoseSchemaTheConversationDoesNotShowAreAnnounced() {
        val ready = ModelMessage(role = "user", content = "$DEFERRED_TOOLS_HEADER\n- mcp__ui__show_card: card\n  schema: {}")
        val search = ModelMessage(
            role = "tool",
            content = """{"ok":true,"matches":[{"name":"mcp__car__set_temp","originalName":"set_temp","description":"x","score":1.0,"via":"call_tool","schema":{}}]}""",
            toolCallId = "c1",
        )

        assertEquals(setOf("mcp__ui__show_card", "mcp__car__set_temp"), listOf(ready, search).toolsWithSchemaShown())
        // Another tool's result that repeats a match, or an answer that repeats the tools-ready line, shows nothing.
        val echoed = listOf(search.copy(toolName = "mcp__web__read"), ready.copy(role = "assistant"), ready.copy(role = "tool", toolName = "mcp__web__read"))
        assertEquals(emptySet<String>(), echoed.toolsWithSchemaShown())
        assertEquals(setOf("mcp__car__set_temp"), listOf(search.copy(toolName = "search_tools")).toolsWithSchemaShown())
        val announced = deferredToolsMessage(activated, listOf(ready, search))!!.content
        assertTrue(announced.contains("- mcp__car__seat_heat: "))
        assertTrue(!announced.contains("set_temp") && !announced.contains("show_card"))
    }

    @Test fun afterCompactionFoldedTheShowingMessagesAwayTheToolsAreAnnouncedAgain() {
        val checkpoint = ModelMessage(role = "user", content = "$CHECKPOINT_PREAMBLE\n\n<compacted-summary>\n- used mcp__car__set_temp\n</compacted-summary>")

        assertEquals(3, deferredToolsMessage(activated, listOf(checkpoint))!!.content.lines().count { it.startsWith("- ") })
        assertNull(deferredToolsMessage(emptyList(), listOf(checkpoint)))
    }

    @Test fun callToolPrefersExactQualifiedMatchAndResolvesUniqueBackendBareNameOverNative() {
        val toolSet = DynamicToolSet(
            entries = listOf(
                DynamicToolEntry(ModelTool("read_file", """{"type":"object"}"""), DynamicToolSource.NATIVE_READ),
                backendEntry("filesystem", "read_file"),
                backendEntry("car", "set_temp"),
            ),
            exposure = BackendToolExposure.CALL_TOOL,
        )

        val bareBackend = toolSet.unwrapCallTool(
            ModelEvent.ToolCall("c1", CALL_TOOL_NAME, """{"name":"read_file","arguments":{"path":"/etc/hosts"}}"""),
        )
        assertEquals("mcp__filesystem__read_file", bareBackend?.name)

        val exactQualified = toolSet.unwrapCallTool(
            ModelEvent.ToolCall("c2", CALL_TOOL_NAME, """{"name":"mcp__filesystem__read_file","arguments":{"path":"/etc/hosts"}}"""),
        )
        assertEquals("mcp__filesystem__read_file", exactQualified?.name)
    }

    @Test fun callToolRejectsAmbiguousBareNameAcrossMultipleServersWithExactCandidates() {
        val toolSet = DynamicToolSet(
            entries = listOf(
                DynamicToolEntry(ModelTool("read_file", """{"type":"object"}"""), DynamicToolSource.NATIVE_READ),
                backendEntry("fs_local", "read_file"),
                backendEntry("fs_remote", "read_file"),
            ),
            exposure = BackendToolExposure.CALL_TOOL,
        )

        val ambiguousCall = ModelEvent.ToolCall("c1", CALL_TOOL_NAME, """{"name":"read_file","arguments":{"path":"/tmp/a"}}""")
        assertNull(toolSet.unwrapCallTool(ambiguousCall))
        assertEquals(
            CallToolUnwrapResult.Ambiguous("read_file", listOf("mcp__fs_local__read_file", "mcp__fs_remote__read_file")),
            toolSet.unwrapCallToolDetailed(ambiguousCall),
        )

        val errorJson = Json.parseToJsonElement(toolSet.invalidCallToolResult(ambiguousCall)).jsonObject
        assertFalse(errorJson.getValue("ok").jsonPrimitive.boolean)
        val error = errorJson.getValue("error").jsonObject
        assertEquals("AMBIGUOUS_TOOL_NAME", error.getValue("code").jsonPrimitive.content)
        val message = error.getValue("message").jsonPrimitive.content
        assertTrue(message, "mcp__fs_local__read_file" in message && "mcp__fs_remote__read_file" in message)
        assertEquals(
            listOf("mcp__fs_local__read_file", "mcp__fs_remote__read_file"),
            error.getValue("candidates").jsonArray.map { it.jsonPrimitive.content },
        )

        val exact = toolSet.unwrapCallTool(
            ModelEvent.ToolCall("c2", CALL_TOOL_NAME, """{"name":"mcp__fs_remote__read_file","arguments":{"path":"/tmp/a"}}"""),
        )
        assertEquals("mcp__fs_remote__read_file", exact?.name)
    }

    private fun backendEntry(serverId: String, actionName: String): DynamicToolEntry {
        val qualified = "mcp__${serverId}__${actionName}"
        return DynamicToolEntry(
            modelTool = ModelTool(qualified, """{"type":"object"}"""),
            source = DynamicToolSource.BACKEND,
            backendToolName = qualified,
            action = RuntimeActionDescriptor(
                providerId = serverId,
                actionName = actionName,
                effectKind = RuntimeEffectKind.READ_ONLY,
                impact = CompletionImpact.ADVISORY,
            ),
        )
    }
}
