package cc.noharry.agent.runtime.thread

import cc.noharry.agent.runtime.log.RecordRedactor
import cc.noharry.agent.runtime.log.SecretValues
import org.junit.Assert.*
import org.junit.Test

class ViewTextStreamTest {
    @Test fun ordinaryChunksAreReleasedImmediately() {
        val stream = ViewTextStream(null) { it }
        repeat(400) { assertEquals("hello", stream.append("hello")) }
        assertEquals("", stream.finish())
    }

    @Test fun unmatchedOrdinaryQuotesDoNotRetainTheRestOfAnAnswer() {
        for (quote in listOf("The screen is 6.1\" wide. ", "The label is \"ordinary text. ", "The label: \"ordinary text. ")) {
            val stream = ViewTextStream(null) { it }
            val shown = StringBuilder(stream.append(quote))
            repeat(8192) {
                val chunk = stream.append("more ")
                assertEquals("Ordinary content must keep streaming after a stray quote", "more ", chunk)
                shown.append(chunk)
            }
            assertEquals(quote + "more ".repeat(8192), shown.toString() + stream.finish())
        }
    }

    @Test fun ordinaryCompletedEscapesDoNotHoldSubsequentProse() {
        for (text in listOf("""{"note":"path\\"} """, """println("path\\") """, """code=\"hello""" + "\nordinary prose ")) {
            val stream = ViewTextStream(null) { it }
            assertEquals(text, stream.append(text))
            repeat(8192) { assertEquals("more ", stream.append("more ")) }
            assertEquals("", stream.finish())
        }
    }

    @Test fun serializedJsonCredentialsStayHiddenAtEverySplitAndInCharacterChunks() {
        val redactor = RecordRedactor(SecretValues())
        val inner = kotlinx.serialization.json.JsonPrimitive("""prefix {"password":"demo-value"}""").toString()
        for (text in listOf("""{"note":$inner}""", "[$inner]", inner, "payload=$inner", "print($inner)",
            """{"note":"{\"password\":\"demo-value\"}"}""",
            """{"note":"{\u0022password\u0022:\u0022demo-value\u0022}"}""")) {
            val expected = text.replace("demo-value", "[redacted]").replace("\\u0022", "\\\"")
            for (split in 0..text.length) {
                val stream = ViewTextStream(null, redactor::redactViewText)
                val joined = stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish()
                assertFalse("Credential value leaked at split $split: $text -> $joined", joined.contains("demo"))
                assertEquals("split $split", expected, joined)
            }
            val stream = ViewTextStream(null, redactor::redactViewText)
            val joined = text.map { stream.append("$it") }.joinToString("") + stream.finish()
            assertFalse(joined.contains("demo"))
            assertEquals(expected, joined)
        }
    }

    @Test fun encodedCredentialGrammarIsSafeAcrossEncodingLevelsAndWrappers() {
        val redactor = RecordRedactor(SecretValues())
        fun grammar(text: String): kotlinx.serialization.json.JsonElement {
            val body = if (text.startsWith("payload=")) text.removePrefix("payload=") else if (text.startsWith("print(")) text.removePrefix("print(").removeSuffix(")") else text
            var tree = kotlinx.serialization.json.Json.parseToJsonElement(body)
            while (tree is kotlinx.serialization.json.JsonPrimitive && tree.isString) tree = kotlinx.serialization.json.Json.parseToJsonElement(tree.content)
            return tree
        }
        val values = listOf("\"demo-value\"", """{"nested":"demo-value"}""", """["demo-value"]""")
        for (value in values) {
            var raw = """{"password":$value}"""
            var safe = """{"password":"[redacted]"}"""
            repeat(3) {
                raw = kotlinx.serialization.json.JsonPrimitive(raw).toString()
                safe = kotlinx.serialization.json.JsonPrimitive(safe).toString()
                for (encoded in listOf(raw, raw.replace("\\\"", "\\u0022"))) {
                    for ((source, expected) in listOf(encoded to safe, "payload=$encoded" to "payload=$safe", "print($encoded)" to "print($safe)")) {
                        for (split in 0..source.length) {
                            val stream = ViewTextStream(null, redactor::redactViewText)
                            val joined = stream.append(source.take(split)) + stream.append(source.drop(split)) + stream.finish()
                            assertFalse("split $split: $source -> $joined", joined.contains("demo"))
                            assertEquals("split $split: $source", grammar(expected), grammar(joined))
                        }
                        val stream = ViewTextStream(null, redactor::redactViewText)
                        val joined = source.map { stream.append("$it") }.joinToString("") + stream.finish()
                        assertFalse("character chunks: $source -> $joined", joined.contains("demo"))
                        assertEquals(grammar(expected), grammar(joined))
                    }
                }
            }
        }
    }

    @Test fun everySplitOfCredentialTextIsSafeAndEquivalent() {
        val secrets = SecretValues().apply { register { listOf("demo-credential-value") } }
        val redactor = RecordRedactor(secrets)
        val texts = listOf("Using demo-credential-value now.", "Bearer abcdefghi done", "Authorization: Bearer abcdefghi done",
            "{\"password\":\"two words hidden\",\"cookie\":\"session hidden\",\"token\":\"abcdefghi\"}",
            "token=abcdefghi end", "api_key=abcdefghi&ok=yes", "Your phone is 13812345678, lat=31.2304")
        for (text in texts) for (split in 0..text.length) {
            val stream = ViewTextStream(secrets, redactor::redactViewText)
            val chunks = listOf(stream.append(text.take(split)), stream.append(text.drop(split)), stream.finish())
            val joined = chunks.joinToString("")
            assertEquals("split $split: $text", redactor.redactViewText(text), joined)
            assertFalse(joined, joined.contains("demo-credential-value"))
            assertFalse(joined, joined.contains("abcdefghi"))
        }
    }

    @Test fun credentialContainersAndSetCookieAreHiddenAtEverySplit() {
        val redactor = RecordRedactor(SecretValues())
        val samples = listOf(
            """{"note":"Cookie: session=demo-value"}""" to """{"note":"Cookie: [redacted]"}""",
            """{"Set-Cookie":"session=demo-value"}""" to """{"Set-Cookie":"[redacted]"}""",
            """{"password":{"value":"demo-value"},"phone":"13812345678"}""" to """{"password":"[redacted]","phone":"13812345678"}""",
            """{"token":["demo-value",{"nested":"value"}]}""" to """{"token":"[redacted]"}""",
        )
        for ((text, expected) in samples) {
            assertEquals(expected, redactor.redactViewText(text))
            for (split in 0..text.length) {
                val stream = ViewTextStream(null, redactor::redactViewText)
                assertEquals("split $split: $text", expected, stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish())
            }
            val stream = ViewTextStream(null, redactor::redactViewText)
            assertEquals(expected, text.map { stream.append("$it") }.joinToString("") + stream.finish())
        }
    }

    @Test fun escapedJsonCredentialKeysCannotBypassEitherView() {
        val text = """{"pa\u0073sword":{"value":"demo-value"},"phone":"13812345678"}"""
        val expected = kotlinx.serialization.json.Json.parseToJsonElement("""{"password":"[redacted]","phone":"13812345678"}""")
        val redactor = RecordRedactor(SecretValues())
        assertEquals(expected, kotlinx.serialization.json.Json.parseToJsonElement(redactor.redactViewText(text)))
        for (split in 0..text.length) {
            val stream = ViewTextStream(null, redactor::redactViewText)
            val joined = stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish()
            assertFalse(joined.contains("demo-value"))
            assertEquals("split $split", expected, kotlinx.serialization.json.Json.parseToJsonElement(joined))
        }
    }

    @Test fun primitiveCredentialFieldsAndWholeHeadersAreHidden() {
        val redactor = RecordRedactor(SecretValues())
        val examples = listOf(
            """{"token":1234,"password":false,"cookie":null}""" to """{"token":"[redacted]","password":"[redacted]","cookie":"[redacted]"}""",
            "Cookie: session=fake; preference=hidden\nNext line" to "Cookie: [redacted]\nNext line",
            "Authorization: Digest username=fake, nonce=hidden\nNext line" to "Authorization: [redacted]\nNext line",
        )
        for ((text, expected) in examples) {
            assertEquals(expected, redactor.redactViewText(text))
            for (split in 0..text.length) {
                val stream = ViewTextStream(null, redactor::redactViewText)
                assertEquals("split $split", expected, stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish())
            }
        }
    }

    @Test fun overlappingKnownSecretsAreNotSplitAcrossReleasedPrefixes() {
        for (secret in listOf("abcabcabcabc", "aaaaaaaaaaaa", "abacabacabac")) {
            val secrets = SecretValues().apply { register { listOf(secret) } }
            val redactor = RecordRedactor(secrets)
            for (text in listOf(secret, "$secret$secret", "Before $secret after", "$secret${secret.take(5)}")) {
                for (split in 0..text.length) {
                    val stream = ViewTextStream(secrets, redactor::redactViewText)
                    val joined = stream.append(text.take(split)) + stream.append(text.drop(split)) + stream.finish()
                    assertEquals("$secret split $split", redactor.redactViewText(text), joined)
                }
                val stream = ViewTextStream(secrets, redactor::redactViewText)
                assertEquals(redactor.redactViewText(text), text.map { stream.append("$it") }.joinToString("") + stream.finish())
            }
        }
    }

    @Test fun characterChunksCannotLeakKnownSecretsOrCredentialValues() {
        val secrets = SecretValues().apply { register { listOf("demo-credential-value") } }
        val redactor = RecordRedactor(secrets)
        for (text in listOf("Using demo-credential-value now.", "Bearer abcdefghi done", "{\"password\":\"two words hidden\"}")) {
            val stream = ViewTextStream(secrets, redactor::redactViewText)
            val joined = text.map { stream.append(it.toString()) }.joinToString("") + stream.finish()
            assertEquals(text, redactor.redactViewText(text), joined)
        }
    }
}
