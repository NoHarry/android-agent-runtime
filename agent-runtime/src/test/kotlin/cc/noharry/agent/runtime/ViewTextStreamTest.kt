package cc.noharry.agent.runtime.thread

import cc.noharry.agent.runtime.log.RecordRedactor
import cc.noharry.agent.runtime.log.SecretValues
import cc.noharry.agent.runtime.log.VIEW_CREDENTIAL_NAMES
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ViewTextStreamTest {
    @Test fun everyCredentialFieldSpellingMatchesTheFinalViewInTreesAndFragments() {
        val redactor = RecordRedactor(SecretValues())
        for (key in VIEW_CREDENTIAL_NAMES) {
            val escaped = key.uppercase().map { "\\u%04x".format(it.code) }.joinToString("")
            for (name in listOf(key, escaped)) {
                val field = "\"$name\" : [\"hidden\", {\"nested\":true}]"
                for (source in listOf("{ $field }", "prefix $field, next")) {
                    val expected = redactor.redactViewText(source)
                    assertFalse(expected, "hidden" in expected)
                    assertTrue(expected, "[redacted]" in expected)
                    assertAllSplits(source, expected)
                }
            }
        }
    }

    @Test fun overwrittenMembersNestedStringsAndKnownSecretsAreSafeAtEverySplit() {
        val secrets = SecretValues().apply { register { listOf("hidden-credential") } }
        val redactor = RecordRedactor(secrets)
        for (json in listOf(
            """{"a":"hidden-credential","a":"ok"}""",
            """{"a":"ok","a":"hidden-credential"}""",
            """{"body":{"password":"hidden"},"\u0062ody":"safe"}""",
            """{"body":"safe","body":{"pa\u0073sword":"hidden"}}""",
            """{"cookie":"hidden","cookie":"[redacted]"}""",
        )) {
            val encoded = JsonPrimitive(json).toString()
            for (source in listOf(json, encoded, """{"envelope":$encoded}""", "[$json]")) {
                val expected = redactor.redactViewText(source)
                assertFalse(expected, "hidden" in expected)
                assertAllSplits(source, expected, secrets)
            }
        }
    }

    @Test fun aClosedJsonPrefixWithTrailingProseKeepsEveryMemberAndItsSpacing() {
        val duplicate = """{"token":"secret","token":"ok"}"""
        val both = """{"token":"[redacted]","token":"[redacted]"}"""
        assertAllSplits("$duplicate done", "$both done")
        val secrets = SecretValues().apply { register { listOf("hidden-credential") } }
        val redactor = RecordRedactor(secrets)
        val examples = listOf(
            duplicate to both,
            """{"a": "hidden-credential"}""" to """{"a": "[redacted]"}""",
            """[{"token": "secret","token": "ok"}]""" to """[{"token": "[redacted]","token": "[redacted]"}]""",
        )
        for ((json, fragment) in examples) {
            val stream = ViewTextStream(secrets, redactor::redactViewText)
            assertEquals("", stream.append(json))
            assertEquals("", stream.append("  "))
            assertEquals("", stream.append("B"))
            assertEquals("$fragment  Basic [redacted]", stream.append("asic YTpi") + stream.finish())
            assertAllSplits("$json done", "$fragment done", secrets)
            assertAllSplits(json, redactor.redactViewText(json), secrets)
        }
    }

    @Test fun invalidObjectAndArrayPrefixesResumeStreamingBeforeFinish() {
        val redactor = RecordRedactor(SecretValues())
        for (prefix in listOf("{\n  if (ready) {\n", "[\n  first line\n", "{\n  \"step\" -> run\n", "[\n  1, 2, next step\n")) {
            val stream = ViewTextStream(null, redactor::redactViewText)
            val start = stream.append(prefix.substring(0, 2)) + stream.append(prefix.substring(2))
            assertEquals("the first impossible JSON token releases the prefix", prefix, start)
            repeat(200) { assertEquals("more text\n", stream.append("more text\n")) }
            assertEquals("", stream.finish())
            assertAllSplits(prefix + "\"token\":\"hidden\" done", prefix + "\"token\":\"[redacted]\" done")
        }
    }

    @Test fun aKnownSecretCanSpanAJsonClosingDelimiterAndTheFollowingProse() {
        val secrets = SecretValues().apply { register { listOf("]boundary-credential") } }
        assertAllSplits("[1]boundary-credential end", "[1[redacted] end", secrets)
    }

    @Test fun basicCredentialsAndProseHaveTheSameBoundariesAtEverySplit() {
        val international = java.util.Base64.getEncoder().encodeToString("用戶:密碼🙂".toByteArray())
        for (token in listOf("YTpi", "Og==", "Ong=", "eDo=", international)) {
            assertAllSplits("Basic $token", "Basic [redacted]")
            assertAllSplits("use basic $token, done", "use basic [redacted], done")
        }
        assertAllSplits("Authorization: Basic invalid-value", "Authorization: [redacted]")
        for (prose in listOf("basic economy", "Basic Analytics", "Basic Settings 🙂", "Basic Ok", "Basic Old", "Basic Os", "Basic Ok==", "Basic Onh=")) {
            assertAllSplits(prose, prose)
        }
    }

    private fun assertAllSplits(text: String, expected: String, secrets: SecretValues = SecretValues()) {
        val redactor = RecordRedactor(secrets)
        assertEquals(text, expected, redactor.redactViewText(text))
        for (at in 0..text.length) {
            val stream = ViewTextStream(secrets, redactor::redactViewText)
            val joined = stream.append(text.substring(0, at)) + stream.append(text.substring(at)) + stream.finish()
            assertEquals("split $at: $text", expected, joined)
        }
        val stream = ViewTextStream(secrets, redactor::redactViewText)
        assertEquals(text, expected, text.map { stream.append(it.toString()) }.joinToString("") + stream.finish())
    }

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
