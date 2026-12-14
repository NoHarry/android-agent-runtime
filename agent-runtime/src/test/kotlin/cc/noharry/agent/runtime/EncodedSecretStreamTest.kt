package cc.noharry.agent.runtime.thread

import cc.noharry.agent.runtime.log.RecordRedactor
import cc.noharry.agent.runtime.log.SecretValues
import cc.noharry.agent.runtime.log.decodeEscapedFragment
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class EncodedSecretStreamTest {
    @Test fun decodedSecretPrefixKeepsItsRawStartThroughAnIncompleteUnicodeEscape() {
        val secrets = SecretValues().apply { register { listOf(SECRET) } }
        for (partial in listOf("demo\\", "demo\\u", "demo\\u00", "demo\\u002d", "demo\\u002dcredential\\u002dva")) {
            assertEquals(partial, 0, decodedSecretBoundary(partial, secrets, partial.length))
            assertEquals("prefix $partial", 7, decodedSecretBoundary("prefix $partial", secrets, 7 + partial.length))
        }
    }

    @Test fun decodedCompleteMatchCannotBeCutByAnotherPendingBoundary() {
        val secrets = SecretValues().apply { register { listOf(SECRET) } }
        val source = "prefix demo\\u002dcredential\\u002dvalue tail"
        assertEquals(7, decodedSecretBoundary(source, secrets, 19))
        assertEquals(source.length, decodedSecretBoundary(source, secrets, source.length))
    }

    @Test fun aDecodedPrefixCannotSplitADifferentCompleteRawSecret() {
        val raw = "beforeABC\\u0022"
        val secrets = SecretValues().apply { register { listOf(raw, "\"credential-demo") } }
        assertEquals(0, decodedSecretBoundary(raw, secrets, raw.length))
        val redactor = RecordRedactor(secrets)
        val stream = ViewTextStream(secrets, redactor::redactViewText)
        assertEquals("[redacted]", stream.append(raw) + stream.finish())
    }

    @Test fun ordinaryEncodedSurrogatePairsKeepTheirCharacterAtEverySplit() {
        for (secrets in listOf(null, SecretValues().apply { register { listOf(SECRET) } })) {
            val redactor = RecordRedactor(secrets ?: SecretValues())
            var body = "{\"note\":\"\\uD83D\\uDE42\"}"
            repeat(3) {
                for (split in 0..body.length) {
                    val stream = ViewTextStream(secrets, redactor::redactViewText)
                    val joined = stream.append(body.take(split)) + stream.append(body.drop(split)) + stream.finish()
                    var tree = Json.parseToJsonElement(joined)
                    while (tree is JsonPrimitive && tree.isString) tree = Json.parseToJsonElement(tree.content)
                    assertEquals("split $split: $body -> $joined", "\uD83D\uDE42", tree.jsonObject.getValue("note").jsonPrimitive.content)
                }
                val stream = ViewTextStream(secrets, redactor::redactViewText)
                val joined = body.map { stream.append("$it") }.joinToString("") + stream.finish()
                var tree = Json.parseToJsonElement(joined)
                while (tree is JsonPrimitive && tree.isString) tree = Json.parseToJsonElement(tree.content)
                assertEquals("character chunks: $body -> $joined", "\uD83D\uDE42", tree.jsonObject.getValue("note").jsonPrimitive.content)
                body = JsonPrimitive(body).toString()
            }
        }
    }

    @Test fun ordinaryInvalidEscapesDoNotRecurseOrHoldFollowingProse() {
        val path = """Path C:\Users\guest"""
        val examples = listOf(path, path + "\nordinary prose ",
            """code=\"hello C:\Users\guest""" + "\nordinary prose ",
            """code=\"hello""" + "\n" + path)
        for (text in examples) {
            val stream = ViewTextStream(null) { it }
            assertEquals(text, stream.append(text))
            repeat(8192) { assertEquals("more ", stream.append("more ")) }
            assertEquals("", stream.finish())
            for (split in 0..text.length) {
                val chunks = ViewTextStream(null) { it }
                assertEquals("split $split: $text", text,
                    chunks.append(text.take(split)) + chunks.append(text.drop(split)) + chunks.finish())
            }
        }
    }

    @Test fun lexicalDecodingMakesProgressBeforeAnotherLayerIsTried() {
        val path = """C:\Users\guest"""
        assertNull(decodeEscapedFragment(path))
        val once = decodeEscapedFragment("""\"hello C:\Users\guest""" + "\nnext")
        assertEquals("\"hello $path\nnext", once)
        assertNull(decodeEscapedFragment(checkNotNull(once)))
    }

    @Test fun invalidPathEscapesCannotPreventRedactingAnEncodedCredential() {
        val secrets = SecretValues().apply { register { listOf(SECRET) } }
        val redactor = RecordRedactor(secrets)
        val text = """code=\"password\":\"demo\u002dcredential\u002dvalue\" Path C:\Users\guest""" + "\nnext"
        for (split in 0..text.length) {
            val stream = ViewTextStream(secrets, redactor::redactViewText)
            val joined = stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish()
            assertFalse("split $split: $joined", joined.contains("demo"))
            assertTrue("split $split: $joined", joined.contains("[redacted]"))
        }
        val stream = ViewTextStream(secrets, redactor::redactViewText)
        val joined = text.map { stream.append("$it") }.joinToString("") + stream.finish()
        assertFalse(joined.contains("demo"))
        assertTrue(joined.contains("[redacted]"))
    }

    @Test fun unicodeEncodedKnownSecretsAreHiddenAtEverySplitAndInCharacterChunks() {
        check(SECRET, "demo\\u002dcredential\\u002dvalue")
        check("demo-\uD83D\uDE42-credential", "demo-\\uD83D\\uDE42-credential")
        check("demo-quote\"-value", "demo-quote\\u0022-value")
        check("demo-slash\\-value", "demo-slash\\u005c-value")
        val base64 = java.util.Base64.getEncoder().encodeToString("user:$SECRET".toByteArray())
        val escaped = base64.mapIndexed { index, char -> if (index % 3 == 0) "\\u%04x".format(char.code) else "$char" }.joinToString("")
        check(SECRET, escaped, exact = false)
    }

    private fun check(secret: String, encoded: String, exact: Boolean = true) {
        val secrets = SecretValues().apply { register { listOf(secret) } }
        val redactor = RecordRedactor(secrets)
        var body = "{\"note\":\"$encoded\"}"
        repeat(3) {
            for (source in listOf(body, "payload=$body", "print($body)")) {
                for (split in 0..source.length) {
                    val stream = ViewTextStream(secrets, redactor::redactViewText)
                    val joined = stream.append(source.take(split)) + stream.append(source.drop(split)) + stream.finish()
                    assertRedacted(source, joined, secret, "split $split", exact)
                }
                val stream = ViewTextStream(secrets, redactor::redactViewText)
                val joined = source.map { stream.append("$it") }.joinToString("") + stream.finish()
                assertRedacted(source, joined, secret, "character chunks", exact)
            }
            body = JsonPrimitive(body).toString()
        }
    }

    private fun assertRedacted(source: String, joined: String, secret: String, split: String, exact: Boolean) {
        var text = if (joined.startsWith("payload=")) joined.removePrefix("payload=")
            else if (joined.startsWith("print(")) joined.removePrefix("print(").removeSuffix(")") else joined
        var tree = Json.parseToJsonElement(text)
        while (tree is JsonPrimitive && tree.isString) { text = tree.content; tree = Json.parseToJsonElement(text) }
        val value = tree.jsonObject.getValue("note").jsonPrimitive.content
        assertFalse("$split: $source -> $joined", value.contains(secret))
        if (exact) assertEquals("$split: $source -> $joined", "[redacted]", value)
        else {
            // Existing raw streaming may release non-secret bytes before a base64 core begins; none of its core may survive.
            assertTrue("$split: $source -> $joined", value.contains("[redacted]"))
            cc.noharry.agent.runtime.log.Secret(secret).base64.forEach { form ->
                assertFalse("$split: $source -> $joined", value.contains(form.core))
            }
        }
    }

    private companion object { const val SECRET = "demo-credential-value" }
}
