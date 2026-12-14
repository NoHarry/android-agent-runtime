package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelImageRequestViewTest {
    private val view = ModelImageRequestView()

    @Test
    fun defaultsUseK6B7KeepingSixToTwelveImages() {
        assertEquals(6, view.keepNewest)
        assertEquals(7, view.foldStep)
        assertEquals(6, LoopLimits().newestImages)
        assertEquals(7, LoopLimits().imageFoldStep)
        val expected = List(13) { 0 } + List(7) { 7 } + List(7) { 14 }
        assertEquals(expected, (0..26).map(view::foldedCount))
        for (total in 6..26) {
            val kept = total - view.foldedCount(total)
            assertTrue("total=$total kept=$kept", kept in 6..12)
        }
    }

    @Test
    fun upToTwelveImagesLeaveTheRequestUntouched() {
        val messages = screenshots(12)

        assertSame(messages, view.apply(messages))
    }

    @Test
    fun foldedImagesBecomePlaceholdersAndNewestSixStay() {
        val messages = screenshots(13)

        val shaped = view.apply(messages)

        assertEquals(List(7) { 0 } + List(6) { 1 }, shaped.map { it.images.size })
        assertTrue(shaped[0].content.endsWith("[image omitted: older images fold first, newer ones follow: obs_0.jpg]"))
        assertTrue(shaped[6].content.endsWith("[image omitted: older images fold first, newer ones follow: obs_6.jpg]"))
        assertEquals(messages[7], shaped[7])
        assertEquals(List(13) { 1 }, messages.map { it.images.size })
    }

    @Test
    fun textOnlyModelGetsNoImages() {
        val shaped = ModelImageRequestView(imageInputEnabled = false).apply(screenshots(2))

        assertEquals(listOf(0, 0), shaped.map { it.images.size })
        assertTrue(shaped[1].content.endsWith("[image omitted: this model accepts text only: obs_1.jpg]"))
    }

    @Test
    fun foldingIsStableAcrossSevenImageBuckets() {
        val at13 = view.apply(screenshots(13))
        val at19 = view.apply(screenshots(19))

        assertEquals(at13.take(13).map { it.content }, at19.take(13).map { it.content })
    }

    @Test
    fun legacyStepThreeAndLoopLimitsValidationWork() {
        val legacy = ModelImageRequestView(keepNewest = 3, foldStep = LEGACY_IMAGE_FOLD_STEP)
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 3, 3, 3, 6, 6, 6, 9), (0..12).map(legacy::foldedCount))
        assertThrows(IllegalArgumentException::class.java) { LoopLimits(imageFoldStep = 0) }
        assertThrows(IllegalArgumentException::class.java) { ModelImageRequestView(foldStep = 0) }
    }

    private fun screenshots(count: Int): List<ModelMessage> =
        (0 until count).map { index ->
            ModelMessage(
                role = "tool",
                content = """{"observationId":"obs_$index"}""",
                toolCallId = "call-$index",
                toolName = "android_observe",
                images = listOf(ModelImage(byteArrayOf(index.toByte(), 1), "image/jpeg", "obs_$index.jpg")),
            )
        }
}
