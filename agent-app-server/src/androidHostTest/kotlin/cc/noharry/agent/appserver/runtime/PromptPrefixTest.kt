@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptPrefixTest {
    @Test fun reportsTheFirstPartThatChangedSinceTheSessionsPreviousRequest() {
        val key = "prefix-test-${System.nanoTime()}"
        fun request(system: String, tools: List<String>, vararg texts: String) = ModelRequest(
            messages = texts.map { ModelMessage(role = "user", content = it) },
            tools = tools.map { ModelTool(it, "{}") },
            system = system,
            promptCacheKey = key,
        )

        assertEquals("first request of this session", PromptPrefix.compare(request("规则", listOf("finish"), "空调")))
        // A tool added at the end still ends the cached prefix there: the messages come after the tools.
        assertEquals(
            "system same 6/6B · tools same 1/2 · messages same 1/2 · first change: tools",
            PromptPrefix.compare(request("规则", listOf("finish", "set_temp"), "空调", "结果")),
        )
        assertEquals(
            "system same 6/6B · tools same 2/2 · messages same 2/3 · first change: none (only appended)",
            PromptPrefix.compare(request("规则", listOf("finish", "set_temp"), "空调", "结果", "完成")),
        )
        assertEquals(
            "system same 6/6B · tools same 2/2 · messages same 0/1 · first change: messages",
            PromptPrefix.compare(request("规则", listOf("finish", "set_temp"), "风量")),
        )
        assertEquals(
            "system same 6/9B · tools same 2/2 · messages same 0/1 · first change: system",
            PromptPrefix.compare(request("规则二", listOf("finish", "set_temp"), "音量")),
        )
    }

    @Test fun comparesImageContentByDigestWithoutRetainingRawImageBytes() {
        val key = "prefix-images-${System.nanoTime()}"
        val bytesCopy1 = byteArrayOf(1, 2, 3, 4, 5)
        val bytesCopy2 = byteArrayOf(1, 2, 3, 4, 5)
        val differentBytes = byteArrayOf(1, 2, 3, 4, 9)
        val tools = listOf(ModelTool("finish", "{}"))

        val first = ModelRequest(
            messages = listOf(ModelMessage("user", "look", images = listOf(ModelImage(bytesCopy1, "image/png", "s1.png", "auto")))),
            tools = tools,
            system = "sys",
            promptCacheKey = key,
        )
        val appendedWithDistinctByteArray = ModelRequest(
            messages = listOf(
                ModelMessage("user", "look", images = listOf(ModelImage(bytesCopy2, "image/png", "s1.png", "auto"))),
                ModelMessage("assistant", "seen"),
            ),
            tools = tools,
            system = "sys",
            promptCacheKey = key,
        )
        val changedImageBytes = ModelRequest(
            messages = listOf(
                ModelMessage("user", "look", images = listOf(ModelImage(differentBytes, "image/png", "s1.png", "auto"))),
                ModelMessage("assistant", "seen"),
            ),
            tools = tools,
            system = "sys",
            promptCacheKey = key,
        )
        val changedImageMeta = ModelRequest(
            messages = listOf(
                ModelMessage("user", "look", images = listOf(ModelImage(differentBytes.copyOf(), "image/png", "s1.png", "high"))),
                ModelMessage("assistant", "seen"),
            ),
            tools = tools,
            system = "sys",
            promptCacheKey = key,
        )

        assertEquals("first request of this session", PromptPrefix.compare(first))
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 1/2 · first change: none (only appended)",
            PromptPrefix.compare(appendedWithDistinctByteArray),
        )
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 0/2 · first change: messages",
            PromptPrefix.compare(changedImageBytes),
        )
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 0/2 · first change: messages",
            PromptPrefix.compare(changedImageMeta),
        )

        val remembered = PromptPrefix.remembered(key)
        assertNotNull(remembered)
        val imgFp = remembered!!.messages.first().images.single()
        assertEquals(64, imgFp.sha256.length)
        assertEquals(differentBytes.size, imgFp.byteSize)
        assertEquals("image/png", imgFp.mediaType)
        assertEquals("s1.png", imgFp.sourcePath)
        assertEquals("high", imgFp.detail)
        // Compact fingerprints never hold ByteArray, ModelImage, or ModelMessage references.
        assertTrue(MessageFingerprint::class.java.declaredFields.none { it.type == ByteArray::class.java || it.type == ModelImage::class.java })
        assertTrue(ImageFingerprint::class.java.declaredFields.none { it.type == ByteArray::class.java || it.type == ModelImage::class.java })
    }

    @Test fun detectsToolSchemaDescriptionAndDeferredChangesEvenWhenNamesStaySame() {
        val key = "prefix-tool-digest-${System.nanoTime()}"
        fun req(tool: ModelTool) = ModelRequest(
            messages = listOf(ModelMessage("user", "hi")),
            tools = listOf(tool),
            system = "sys",
            promptCacheKey = key,
        )

        val base = ModelTool("lookup", """{"type":"object","properties":{"id":{"type":"string"}}}""", deferred = false, description = "v1")
        assertEquals("first request of this session", PromptPrefix.compare(req(base)))
        assertEquals(
            "system same 3/3B · tools same 1/1 · messages same 1/1 · first change: none (only appended)",
            PromptPrefix.compare(req(base.copy())),
        )
        assertEquals(
            "system same 3/3B · tools same 0/1 · messages same 1/1 · first change: tools",
            PromptPrefix.compare(req(base.copy(schemaJson = """{"type":"object","properties":{"id":{"type":"integer"}}}"""))),
        )
        assertEquals(
            "system same 3/3B · tools same 0/1 · messages same 1/1 · first change: tools",
            PromptPrefix.compare(req(base.copy(schemaJson = """{"type":"object","properties":{"id":{"type":"integer"}}}""", description = "v2"))),
        )
        assertEquals(
            "system same 3/3B · tools same 0/1 · messages same 1/1 · first change: tools",
            PromptPrefix.compare(req(base.copy(schemaJson = """{"type":"object","properties":{"id":{"type":"integer"}}}""", description = "v2", deferred = true))),
        )
    }
}
