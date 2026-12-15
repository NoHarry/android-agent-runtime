@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InputOriginTest {
    @Test
    fun attributesAreDefensivelyCopiedAndImmutable() {
        val source = linkedMapOf("client.kind" to "terminal", "locale_tag" to "en-US")
        val typed = InputOrigin.Typed(source)
        source["injected"] = "mutated"

        assertEquals(mapOf("client.kind" to "terminal", "locale_tag" to "en-US"), typed.attributes)
        assertNull(typed.attributes as? MutableMap<*, *>)

        val copied = typed.copy(attributes = linkedMapOf("new-key" to "v1"))
        assertEquals(mapOf("new-key" to "v1"), copied.attributes)
        assertNotEquals(typed, copied)
    }

    @Test
    fun validatesAttributeBoundsKeysAndControlCharacters() {
        val sixteen = (1..16).associate { index -> "k$index" to "v$index" }
        assertEquals(16, InputOrigin.Typed(sixteen).attributes.size)

        val seventeen = (1..17).associate { index -> "k$index" to "v$index" }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(seventeen) }

        val maxKey = "a" + "b".repeat(63)
        val maxValue = "x".repeat(128)
        assertEquals(maxValue, InputOrigin.Typed(mapOf(maxKey to maxValue)).attributes[maxKey])

        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("" to "ok")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("Upper" to "ok")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("1digit" to "ok")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("a/b" to "ok")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("a" + "b".repeat(64) to "ok")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("ok" to "x".repeat(129))) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("ok" to "line1\nline2")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("ok" to "tab\there")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("ok" to "cr\rhere")) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Typed(mapOf("ok" to "nul\u0000byte")) }
    }

    @Test
    fun validatesSubtypeIdentifiersAndReasons() {
        assertNull(InputOrigin.Voice().channelId)
        assertEquals("ch-1", InputOrigin.Voice("ch-1").channelId)
        assertFailsWith<IllegalArgumentException> { InputOrigin.Voice("   ") }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Voice("c".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Voice("ch\n1") }

        assertEquals("webhook", InputOrigin.External("webhook").source)
        assertFailsWith<IllegalArgumentException> { InputOrigin.External("") }
        assertFailsWith<IllegalArgumentException> { InputOrigin.External("s".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.External("src\t1") }

        assertNull(InputOrigin.Ambiguous().reason)
        assertEquals("mixed_input_origins", InputOrigin.Ambiguous("mixed_input_origins").reason)
        assertFailsWith<IllegalArgumentException> { InputOrigin.Ambiguous(" ") }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Ambiguous("r".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { InputOrigin.Ambiguous("bad\u0001reason") }
    }

    @Test
    fun mergePreservesEqualOriginsAndDegradesMixedToAmbiguous() {
        val typed = InputOrigin.Typed(mapOf("client" to "cli"))
        val typedSame = InputOrigin.Typed(mapOf("client" to "cli"))
        val typedOther = InputOrigin.Typed(mapOf("client" to "web"))
        val voiceA = InputOrigin.Voice("ch-a")
        val voiceB = InputOrigin.Voice("ch-b")
        val mixed = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)

        assertNull(InputOrigin.merge(null, null))
        assertEquals(typed, InputOrigin.merge(typed, typedSame))
        assertEquals(voiceA, InputOrigin.merge(voiceA, InputOrigin.Voice("ch-a")))
        assertEquals(mixed, InputOrigin.merge(typed, voiceA))
        assertEquals(mixed, InputOrigin.merge(voiceA, voiceB))
        assertEquals(mixed, InputOrigin.merge(typed, typedOther))
        assertEquals(mixed, InputOrigin.merge(typed, null))
        assertEquals(mixed, InputOrigin.merge(null, voiceA))
        assertEquals(mixed, InputOrigin.merge(mixed, typed))
        assertTrue(InputOrigin.merge(typed, InputOrigin.External("cron")) is InputOrigin.Ambiguous)
    }
}
