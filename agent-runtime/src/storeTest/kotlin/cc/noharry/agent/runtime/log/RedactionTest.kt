package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.LogFixture.Companion.THREAD
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Redaction in place and the encoding guards (`docs/design/log-as-source-detail.md` 1.6). */
internal abstract class RedactionTest {
    abstract val driver: StoreDriver

    private val fixture by lazy { LogFixture(driver, LogFixture.QUICK) }

    @After
    fun close() = fixture.close()

    /** Registers [values] as secrets of the store and creates the thread. */
    private fun log(vararg values: String): ThreadLog {
        fixture.logs.secrets.register { values.toList() }
        return fixture.create()
    }

    /** The thread read back from the database by another store, as text. */
    private fun stored(): String = fixture.reopen().open(THREAD)!!.all().joinToString("\n") { it.data.toString() }

    @Test
    fun aKnownSecretIsRedactedInEveryStringOfEveryRecordAndMemoryEqualsTheDatabase() {
        val key = "sk-live-0123456789abcdef"
        fixture.logs.secrets.register { listOf(key) }
        val log = fixture.create(data = obj("id" to THREAD, "options" to obj("instructions" to "use $key")))
        val record = log.append(
            RecordType.MESSAGE,
            obj("origin" to "INPUT", "m" to obj("role" to "user", "content" to "my key is $key, twice: $key"), "parts" to listOf("a", obj("deep" to listOf(key)))),
            SpanRef("span-1", "turn-1"),
        )
        log.flushNow()

        assertEquals("\"my key is [redacted], twice: [redacted]\"", (record.data["m"] as JsonObject)["content"].toString())
        assertEquals(obj("deep" to listOf("[redacted]")), (record.data["parts"] as JsonArray)[1])
        val memory = log.all()
        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals(memory, reopened.all())
        assertFalse(reopened.all().toString().contains(key))
        assertTrue(reopened.all().first().data.toString().contains("use [redacted]"))
    }

    @Test
    fun valuesShorterThanEightCharactersAreLeftAlone() {
        val log = log("short1", "exactly8")
        assertEquals("\"short1 and [redacted]\"", log.append(RecordType.MESSAGE, obj("text" to "short1 and exactly8")).data["text"].toString())
    }

    @Test
    fun catalogueFieldNamesNumbersBooleansAndTheEnvelopeNeverChange() {
        val log = log("12345678", "approvalPolicy", "span-0001")
        val record = log.append(
            RecordType.THREAD_OPTIONS,
            obj("set" to obj("approvalPolicy" to "ASK", "budget" to 12345678, "on" to true), "note" to "12345678 approvalPolicy"),
            SpanRef("span-0001"),
            cause = listOf(0),
        )
        log.flushNow()

        assertEquals("span-0001", record.span)
        assertEquals(obj("set" to obj("approvalPolicy" to "ASK", "budget" to 12345678, "on" to true), "note" to "[redacted] [redacted]"), record.data)
        assertEquals(record, fixture.reopen().open(THREAD)!!.all(from = 1).single())
    }

    @Test
    fun aSecretAsAKeyIsRedactedAndCollidingKeysAreNumbered() {
        val key = "tok+en/abc=123456"
        val log = log(key)
        val record = log.append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to obj(key to "v", "[redacted]" to "w", "$key!" to "z")))
        log.flushNow()

        assertEquals(obj("[redacted]" to "v", "[redacted]#2" to "w", "[redacted]!" to "z"), record.data["body"])
        assertFalse(stored().contains(key))
    }

    @Test
    fun encodedFormsOfASecretAreFound() {
        val key = "s3cr3t/pass word+42"
        val log = log(key)
        val forms = listOf(
            "GET /x?t=" + URLEncoder.encode(key, "UTF-8"),
            "GET /x?t=" + URLEncoder.encode(key, "UTF-8").lowercase().replace("get", "GET"),
            "GET /x?t=s3cr3t%2Fpass%20word%2B42&y=1",
            "{\"arguments\":" + LogCodec.quote("{\"token\":${LogCodec.quote(key)}}") + "}",
        )
        forms.forEach { text ->
            val content = log.append(RecordType.TOOL_RESULT, obj("content" to text)).data["content"].toString()
            assertFalse(text, content.contains("s3cr3t") || content.contains("S3CR3T"))
            assertTrue(content, content.contains("[redacted]"))
        }
        listOf("", "u", "us").forEach { prefix ->
            val basic = Base64.getEncoder().encodeToString("$prefix:$key".toByteArray())
            val urlSafe = Base64.getUrlEncoder().encodeToString("$prefix$key-tail".toByteArray())
            val alone = log.append(RecordType.TOOL_RESULT, obj("content" to "Authorization: Basic $basic and $urlSafe end")).data["content"]
            assertEquals("\"Authorization: Basic [redacted] and [redacted] end\"", alone.toString())
        }
        assertFalse(stored().contains(Base64.getEncoder().encodeToString(key.toByteArray()).take(12)))
    }

    @Test
    fun sourcesAreReadOffTheAppendPathAtMostOnceASecond() {
        val now = AtomicLong(0)
        val refreshes = ArrayList<Runnable>()
        val secrets = SecretValues({ now.get() }) { refreshes += it }
        val reads = AtomicInteger()
        var current = listOf("first-secret-value")
        secrets.register {
            reads.incrementAndGet()
            current
        }
        assertEquals("read at once when added", 1, reads.get())
        repeat(20) { secrets.current() }
        assertEquals(1, reads.get())

        current = listOf("second-secret-value")
        now.addAndGet(1_000)
        assertEquals(listOf("first-secret-value"), secrets.current().map { it.value })
        assertEquals("never on the caller's thread", 1, reads.get())
        assertEquals(1, refreshes.size)
        secrets.current()
        assertEquals("one refresh at a time", 1, refreshes.size)
        refreshes.removeAt(0).run()
        assertEquals(listOf("second-secret-value"), secrets.current().map { it.value })

        val added = secrets.register { listOf("third-secret-value") }
        assertTrue(secrets.current().any { it.value == "third-secret-value" })
        added.close()
        assertEquals(listOf("second-secret-value"), secrets.current().map { it.value })
    }

    @Test
    fun aSlowSecretSourceDelaysNoAppend() {
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val log = fixture.create()
        fixture.logs.secrets.register {
            if (calls.incrementAndGet() > 1) release.await(30, TimeUnit.SECONDS)
            listOf("slow-secret-value")
        }
        fixture.clock.addAndGet(10_000)
        val started = System.nanoTime()
        repeat(200) { log.append(RecordType.MESSAGE, obj("text" to "slow-secret-value $it")) }
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue("the refresh is waiting in the source", eventually { calls.get() == 2 })
        assertTrue("appends took $millis ms", millis < 5_000)
        assertEquals("\"[redacted] 199\"", log.all().last().data["text"].toString())
        release.countDown()
    }

    @Test
    fun aSourceThatThrowsKeepsItsLastValues() {
        val now = AtomicLong(0)
        val secrets = SecretValues({ now.get() }) { it.run() }
        var fail = false
        secrets.register {
            check(!fail)
            listOf("kept-secret-value")
        }
        fail = true
        now.addAndGet(5_000)
        secrets.current()
        assertEquals(listOf("kept-secret-value"), secrets.current().map { it.value })
    }

    @Test
    fun credentialPatternsAreRedactedOnlyWhereTheModelNeverReadsThem() {
        val log = fixture.create()
        val leaky = "Authorization: Bearer abc.def.ghi and sk-test_abcd_efgh_ijkl api_key=hunter22 Authorization: Basic dXNlcjpw"
        val headers = """{"Authorization":"Basic dXNlcjpwYXNz","x-api-key":"abcd1234efgh"} access_token=zzzzzzzz&next=1"""
        val diag = log.append(RecordType.DIAG, obj("kind" to "TRACE", "body" to obj("line" to leaky, "json" to headers)))
        val transport = log.append(RecordType.FACT, obj("ns" to "a2a", "kind" to "transport", "body" to obj("request" to leaky)))
        val otherFact = log.append(RecordType.FACT, obj("ns" to "a2a", "kind" to "delegated", "body" to obj("request" to leaky)))
        val message = log.append(RecordType.MESSAGE, obj("m" to obj("role" to "user", "content" to leaky)))
        val failed = log.append(RecordType.RUN_FINISHED, obj("status" to "FAILED", "error" to obj("code" to "HTTP_401", "message" to leaky, "recoverable" to false)))

        val expected = "Authorization: [redacted] and [redacted] api_key=[redacted] Authorization: [redacted]"
        assertEquals("\"$expected\"", (diag.data["body"] as JsonObject)["line"].toString())
        assertEquals(
            """{"Authorization":"[redacted]","x-api-key":"[redacted]"} access_token=[redacted]&next=1""",
            ((diag.data["body"] as JsonObject)["json"] as JsonPrimitive).content,
        )
        assertEquals("\"$expected\"", (transport.data["body"] as JsonObject)["request"].toString())
        assertEquals("\"$leaky\"", (otherFact.data["body"] as JsonObject)["request"].toString())
        assertEquals("\"$leaky\"", (message.data["m"] as JsonObject)["content"].toString())
        assertEquals(obj("code" to "HTTP_401", "message" to expected, "recoverable" to false), failed.data["error"])
    }

    @Test
    fun aCredentialInAHeaderMapOrAJsonTokenResponseIsRedactedWherePatternsApply() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJlLXByb2Jl"
        val dumped = redactPatterns("headers={Authorization=[Bearer $jwt], Accept=[*/*]}")
        val token = redactPatterns("""{"access_token":"$jwt","token_type":"Bearer","expires_in":3600}""")
        assertFalse("header map: $dumped", dumped.contains(jwt))
        assertFalse("token response: $token", token.contains(jwt))
        assertTrue(dumped, dumped.contains("Accept=[*/*]"))
        val log = fixture.create()
        val body = log.append(RecordType.DIAG, obj("kind" to "TRACE", "body" to obj("response" to """{"refresh_token":"$jwt","scope":"x"}""")))
        val response = ((body.data["body"] as JsonObject)["response"] as JsonPrimitive).content
        assertEquals("""{"refresh_token":"[redacted]","scope":"x"}""", response)
    }

    @Test
    fun aSecretInsideRawJsonTextLeavesItJson() {
        val log = log("4111111111111111", "secret-word-value")
        val arguments = """{"card":4111111111111111,"amount":5,"note":"has secret-word-value inside","list":[4111111111111111]}"""
        val call = log.append(RecordType.TOOL_CALL, obj("request" to 1, "index" to 0, "callId" to "c1", "name" to "pay", "arguments" to arguments))
        val redacted = (call.data["arguments"] as JsonPrimitive).content
        assertEquals("""{"card":"[redacted]","amount":5,"note":"has [redacted] inside","list":["[redacted]"]}""", redacted)
        assertTrue(kotlinx.serialization.json.Json.parseToJsonElement(redacted) is JsonObject)
        val plain = log.append(RecordType.MESSAGE, obj("text" to "card 4111111111111111 here")).data["text"].toString()
        assertEquals("\"card [redacted] here\"", plain)
    }

    @Test
    fun aToolSchemaWithAPasswordPropertyIsKeptWhole() {
        val log = fixture.create()
        val schema = """{"type":"object","properties":{"password":{"type":"string"},"api_key":{"type":"string"}}}"""
        val header = log.append(RecordType.REQUEST_HEADER, obj("tools" to listOf(obj("name" to "login", "schema" to schema))))
        log.flushNow()

        assertEquals(schema, (((header.data["tools"] as JsonArray)[0] as JsonObject)["schema"] as JsonPrimitive).content)
        assertEquals(2, fixture.reopen().open(THREAD)!!.all().size)
    }

    @Test
    fun aSecretInsideALongStringNeverReachesTheBlob() {
        val key = "very-secret-token-42"
        val log = log(key)
        val record = log.append(RecordType.TOOL_RESULT, obj("content" to "x".repeat(40_000) + key))
        log.flushNow()

        val sha = ((record.data["content"] as JsonObject)[LongStrings.BLOB_KEY] as JsonPrimitive).content
        val blob = fixture.reopen().open(THREAD)!!.readBlob(sha)!!.decodeToString()
        assertTrue(blob.endsWith("[redacted]"))
        assertFalse(blob.contains(key))
    }

    @Test
    fun aTextBlobIsRedactedAndABinaryBlobIsKeptAsGiven() {
        val key = "attached-secret-99"
        val log = log(key)
        val text = log.putBlob("note: $key".toByteArray(), "text/plain; charset=utf-8")
        val json = log.putBlob("{\"k\":\"$key\"}".toByteArray(), "application/vnd.x+json")
        val binary = log.putBlob("raw $key".toByteArray(), "application/octet-stream")
        log.append(RecordType.MESSAGE, obj("blobs" to listOf(text, json, binary)))
        log.flushNow()

        val reopened = fixture.reopen().open(THREAD)!!
        assertEquals("note: [redacted]", reopened.readBlob(text)!!.decodeToString())
        assertEquals("{\"k\":\"[redacted]\"}", reopened.readBlob(json)!!.decodeToString())
        assertEquals("raw $key", reopened.readBlob(binary)!!.decodeToString())
        assertEquals(sha256Hex("note: [redacted]".toByteArray()), text)
    }

    @Test
    fun aLoneSurrogateBecomesTheReplacementCharacterAndMemoryEqualsTheDatabase() {
        val log = fixture.create()
        val cut = "cut emoji: " + "😀".take(1)
        val kept = log.append(RecordType.MESSAGE, obj("text" to cut, cut to "as a key"))
        log.flushNow()

        assertEquals(obj("text" to "cut emoji: �", "cut emoji: �" to "as a key"), kept.data)
        assertEquals(kept, fixture.reopen().open(THREAD)!!.all(from = 1).single())
    }

    @Test
    fun aNonFiniteNumberIsRefused() {
        val log = fixture.create()
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                log.append(RecordType.FACT, obj("ns" to "x", "kind" to "y", "body" to obj("v" to JsonPrimitive(value))))
            }
        }
        assertEquals(1L, log.append(RecordType.MESSAGE, obj("n" to 1.5)).seq)
    }
}
