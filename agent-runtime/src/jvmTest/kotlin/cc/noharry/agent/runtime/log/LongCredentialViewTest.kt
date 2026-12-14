package cc.noharry.agent.runtime.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

class LongCredentialViewTest {
    private val redactor = RecordRedactor(SecretValues())

    @Test fun credentialKeysSurviveRefreshButChangeOnHashCollidingRotation() {
        val secrets = SecretValues()
        var value = "test-key-Aa"
        secrets.register { listOf(value) }
        val first = secrets.credentialsKey()
        secrets.refresh()
        assertEquals(first, secrets.credentialsKey())
        value = "test-key-BB"
        assertEquals("test-key-Aa".hashCode(), value.hashCode())
        secrets.refresh()
        assertTrue(first != secrets.credentialsKey())
        assertEquals("[redacted]", RecordRedactor(secrets).redactViewText(value))
    }

    @Test fun aLargeOrdinaryJsonStringIsPreservedWithoutRecursiveMatching() {
        val text = """{"response":"${"long answer ".repeat(5_000)}"}"""
        assertEquals(text, redactor.redactViewText(text))
    }

    @Test fun aLargeCredentialStringIsMaskedWithoutRecursiveMatching() {
        val text = """{"password":"${"private value ".repeat(5_000)}"}"""
        assertEquals("""{"password":"[redacted]"}""", redactor.redactViewText(text))
        assertEquals("""{"password":"[redacted]"}""", redactPatterns(text))
    }

    @Test fun longEscapedStringsKeepTheirBoundaryBeforeTheNextCredential() {
        val value = "ordinary \\\"quote\\\" ".repeat(5_000)
        val text = """{"text":"$value","token":"credential-value"}"""
        assertEquals("""{"text":"$value","token":"[redacted]"}""", redactor.redactViewText(text))
    }

    @Test fun largeJsonWithManyEscapedQuotesPreservesProse() {
        val prose = "She said \\\"basic economy\\\" and \\\"Basic Analytics\\\" work well. ".repeat(2_500)
        val text = """{"kind":"local_tool_hints","input":"$prose","password":"top-secret-value"}"""
        val redacted = redactor.redactViewText(text)
        assertEquals("""{"kind":"local_tool_hints","input":"$prose","password":"[redacted]"}""", redacted)
    }

    @Test fun nonJsonFragmentWorkScalesWithInputEvenWithEscapedQuotesAndManyColons() {
        val segment = """note: \"ordinary\": "not-a-key": "pa\u0073sword" : ["hidden", {"nested":"a\"b"}], """
        val masked = """note: \"ordinary\": "not-a-key": "pa\u0073sword" : "[redacted]", """
        val reads = listOf(128, 512, 2048).map { size ->
            val text = CountedText("not JSON " + segment.repeat(size) + "\"token\":\"unfinished")
            assertEquals("not JSON " + masked.repeat(size) + "\"token\":\"[redacted]\"", redactViewFields(text))
            assertTrue(text.reads in text.length..(text.length * 10))
            text.reads
        }
        reads.zipWithNext().forEach { (small, large) -> assertTrue("4x input: $reads", large <= small * 5) }
    }

    private class CountedText(private val source: String) : CharSequence {
        var reads = 0
        override val length get() = source.length
        override fun get(index: Int): Char { reads++; return source[index] }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            reads += endIndex - startIndex
            return source.subSequence(startIndex, endIndex)
        }
        override fun toString(): String = source
    }

    @Test fun duplicateAndEscapedMembersNeverRestoreTheOverwrittenSource() {
        val known = SecretValues().apply { register { listOf("fixture-credential") } }
        val view = RecordRedactor(known)
        val first = """{"outer":[{"a":"fixture-credential","a":"ok: \"quoted\""}]}"""
        val last = """{"outer":[{"a":"ok","a":"fixture-credential"}]}"""
        assertEquals("""{"outer":[{"a":"ok: \"quoted\""}]}""", view.redactViewText(first))
        assertEquals("""{"outer":[{"a":"[redacted]"}]}""", view.redactViewText(last))
        val nested = JsonPrimitive(first).toString()
        assertFalse(view.redactViewText("""{"body":$nested}""").contains("fixture-credential"))
        assertEquals("""{"a":"ok"}""", view.redactViewText("""{"a":{"password":"hidden"},"\u0061":"ok"}"""))
        assertEquals("""{"Bearer [redacted]":"ok"}""", view.redactViewText("""{"Bearer hidden":"ok"}"""))
        assertEquals("""prefix \"password\":\"[redacted]\"""", view.redactViewText("""prefix \"password\":\"hidden\""""))
    }

    @Test fun writingJsonTextStillReencodesTheWalkedTreeWhenRawReplacementChangedIt() {
        val raw = """{"a":"fixture-credential","a":"ok"}"""
        val known = SecretValues().apply { register { listOf("fixture-credential") } }
        val data = JsonObject(mapOf("arguments" to JsonPrimitive(raw)))
        val result = RecordRedactor(known).redact(RecordType.TOOL_CALL.wireName, data, data.toString())
        assertEquals(JsonPrimitive("""{"a":"ok"}"""), result["arguments"])
        val untouched = """{"password":"model input","password":"kept"}"""
        val original = JsonObject(mapOf("arguments" to JsonPrimitive(untouched)))
        assertEquals(original, redactor.redact(RecordType.TOOL_CALL.wireName, original, original.toString()))
    }

    @Test fun ordinaryBasicProseIsPreservedWhileRealBasicCredentialsAreRedacted() {
        val prose = "It is basic economy and Basic Analytics with basic setup, plus Basic Settings, Basic Ok, Basic Old and Basic Os."
        assertEquals(prose, redactor.redactViewText(prose))
        assertEquals(prose, redactPatterns(prose))

        assertEquals("Basic [redacted]", redactor.redactViewText("Basic dXNlcjpw"))
        assertEquals("Basic [redacted]", redactor.redactViewText("Basic dXNlcjpwYXNz"))
        assertEquals("Basic [redacted]", redactor.redactViewText("Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ=="))
        assertEquals("Authorization: [redacted]", redactor.redactViewText("Authorization: Basic anything-here"))
        for (token in listOf("Og", "Ong", "Ok==", "Onh=")) {
            assertEquals("Basic $token", redactor.redactViewText("Basic $token"))
        }
        for (plain in listOf("a:b", ":", ":x", "x:", "用戶:密碼🙂", "a:b:c")) {
            val encoded = java.util.Base64.getEncoder().encodeToString(plain.toByteArray())
            assertEquals("Basic [redacted]", redactor.redactViewText("Basic $encoded"))
        }
        for (plain in listOf("no colon", "user:\npass", "\u007f:pass")) {
            val encoded = java.util.Base64.getEncoder().encodeToString(plain.toByteArray())
            assertEquals("Basic $encoded", redactor.redactViewText("Basic $encoded"))
        }
    }

    @Test fun streamingTruncatedAndUnicodeEscapedCredentialFieldsStayMasked() {
        assertEquals("{\"password\":\"[redacted]\"", redactor.redactViewFragment("{\"password\":\"unterminated"))
        assertEquals("""{"pa\u0073sword":"[redacted]"}""", redactViewFields("""{"pa\u0073sword":"secret-val"}"""))
    }
}
