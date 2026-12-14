@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PromptPrefixKmpTest {
    @Test
    fun comparesSystemToolsMessagesAndUsesModelImageSha256Directly() {
        val key = "kmp-prefix-test"
        val customSha = "a".repeat(64)
        val image = ModelImage(
            bytes = byteArrayOf(10, 20, 30),
            mediaType = "image/png",
            sourcePath = "frame.png",
            detail = "auto",
            sha256 = customSha,
        )
        val tools = listOf(ModelTool("lookup", """{"type":"object"}""", description = "find"))
        val first = ModelRequest(
            messages = listOf(ModelMessage("user", "look", images = listOf(image))),
            tools = tools,
            system = "sys",
            promptCacheKey = key,
        )
        assertEquals("first request of this session", PromptPrefix.compare(first))

        val fp = assertNotNull(PromptPrefix.remembered(key))
        assertEquals(customSha, fp.messages.single().images.single().sha256)

        val appended = first.copy(messages = first.messages + ModelMessage("assistant", "ok"))
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 1/2 · first change: none (only appended)",
            PromptPrefix.compare(appended),
        )
        val changedImage = appended.copy(
            messages = listOf(
                ModelMessage("user", "look", images = listOf(ModelImage(byteArrayOf(10, 20, 31), "image/png", "frame.png"))),
                ModelMessage("assistant", "ok"),
            ),
        )
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 0/2 · first change: messages",
            PromptPrefix.compare(changedImage),
        )
    }

    @Test
    fun evictsOldestCacheKeyBeyondCapacity() {
        val prefix = "kmp-evict-"
        for (i in 0..18) {
            PromptPrefix.compare(
                ModelRequest(
                    messages = listOf(ModelMessage("user", "m$i")),
                    tools = emptyList(),
                    system = "s",
                    promptCacheKey = "$prefix$i",
                ),
            )
        }
        assertNull(PromptPrefix.remembered("${prefix}0"))
        assertNotNull(PromptPrefix.remembered("${prefix}18"))
    }
}
