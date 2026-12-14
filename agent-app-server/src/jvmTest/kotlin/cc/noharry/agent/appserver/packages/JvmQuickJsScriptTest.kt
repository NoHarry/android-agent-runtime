@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real QuickJS execution tests on JVM (`app.cash.zipline:zipline-jvm:1.16.0`): fractional number parsing, JSON
 * round-trip, timeout/memory/stack/error handling, host bridge callbacks (`http`, `tool`, `storage`, `log`), and
 * JVM ECDSA P-256 package signature verification.
 */
class JvmQuickJsScriptTest {
    @Test
    fun defaultJvmSandboxUsesRealQuickJs() {
        val engine = defaultJsSandboxEngine()
        assertTrue(engine is JvmQuickJsSandbox)
        assertEquals("jvm-quickjs", engine.name)
        assertTrue(engine.available)
    }

    @Test
    fun executesRealQuickJsWithJsonRoundTripAndFractionalNumbers() = runBlocking {
        val input = JsonObject(mapOf("from" to JsonPrimitive("Bern"), "to" to JsonPrimitive("Basel"), "cups" to JsonPrimitive(2)))
        val script = """
            function run(input) {
              return {
                route: input.from + "-" + input.to,
                sum: 0.5 + 0.25,
                exactFraction: (0.5 + 0.25) === 0.75,
                ml: Math.round(input.cups * 236.588),
                half: parseFloat("0.5"),
                parsed: JSON.parse("[1.25]")[0],
                nested: { tags: ["a", "b"], empty: null }
              };
            }
        """.trimIndent()
        val result = JvmQuickJsSandbox.default.openSession().use { session ->
            session.runScriptTool(script, input)
        }
        assertTrue(result.error, result.ok)
        val obj = result.value as JsonObject
        assertEquals("Bern-Basel", obj["route"]?.jsonPrimitive?.content)
        assertEquals(0.75, obj["sum"]!!.jsonPrimitive.double, 0.0)
        assertEquals("true", obj["exactFraction"]?.jsonPrimitive?.content)
        assertEquals(473, obj["ml"]?.jsonPrimitive?.int)
        assertEquals(0.5, obj["half"]!!.jsonPrimitive.double, 0.0)
        assertEquals(1.25, obj["parsed"]!!.jsonPrimitive.double, 0.0)
        val nested = obj["nested"] as JsonObject
        assertEquals(listOf("a", "b"), (nested["tags"] as JsonArray).map { it.jsonPrimitive.content })
        assertEquals(JsonNull, nested["empty"])
    }

    @Test
    fun enforcesTimeoutAndRecoversCleanly() = runBlocking {
        val started = System.nanoTime()
        val timedOut = JvmQuickJsSandbox.default.openSession().use { session ->
            session.runScriptTool("function run() { while (true) {} }", JsonObject(emptyMap()), timeoutSeconds = 1)
        }
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assertFalse(timedOut.ok)
        assertEquals(JsSandboxErrorKind.TIMEOUT, timedOut.errorKind)
        assertTrue(timedOut.error, "the script ran over its time (1 s)" in timedOut.error)
        assertTrue("stopped after $elapsedMillis ms", elapsedMillis in 900L..5_000L)

        val next = JvmQuickJsSandbox.default.openSession().use { session ->
            session.runScriptTool("function run() { return 42; }", JsonObject(emptyMap()))
        }
        assertTrue(next.error, next.ok)
        assertEquals("42", next.value?.jsonPrimitive?.content)
    }

    @Test
    fun enforcesTimeoutAcrossSuspendedHostBridgeCalls() = runBlocking {
        val bridgeCancelled = CompletableDeferred<Unit>()
        val slowBridge = object : JsHostBridge {
            override suspend fun call(name: String, argumentsJson: String): String {
                try {
                    delay(10_000L)
                    return """{"value":"late"}"""
                } finally {
                    bridgeCancelled.complete(Unit)
                }
            }
        }
        val script = """function run() { return host.tool("slow", {}); }"""
        val started = System.nanoTime()
        val result = JvmQuickJsSandbox.default.openSession(JsSandboxLimits(timeoutMillis = 250L)).use { session ->
            session.runScriptTool(script, JsonObject(emptyMap()), timeoutSeconds = 5, bridge = slowBridge)
        }
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
        assertFalse(result.ok)
        assertEquals(JsSandboxErrorKind.TIMEOUT, result.errorKind)
        assertTrue("expected prompt timeout around 250ms, took $elapsedMillis ms", elapsedMillis in 150L..2_500L)
        assertTrue("hung bridge.call() must be cancelled on timeout", bridgeCancelled.isCompleted)
    }

    @Test
    fun enforcesMemoryStackAndScriptErrors() = runBlocking {
        val limits = ScriptLimits(memoryBytes = 4L * 1024 * 1024)
        JvmQuickJsSandbox.default.openSession().use { session ->
            val oom = session.runScriptTool(
                "function run() { const all = []; while (true) all.push(new Array(100000).fill(7)); }",
                JsonObject(emptyMap()),
                limits = limits,
            )
            assertFalse(oom.ok)
            assertTrue(oom.error, "memory" in oom.error.lowercase())

            val stack = session.runScriptTool(
                "function deep(n) { return deep(n + 1) + 1; } function run() { return deep(0); }",
                JsonObject(emptyMap()),
            )
            assertFalse(stack.ok)
            assertTrue(stack.error, "stack" in stack.error.lowercase())

            val thrown = session.runScriptTool("function run() { throw new Error('boom'); }", JsonObject(emptyMap()))
            assertFalse(thrown.ok)
            assertTrue(thrown.error, "boom" in thrown.error)

            val syntax = session.runScriptTool("function run() { return 1 +; }", JsonObject(emptyMap()))
            assertFalse(syntax.ok)

            val promise = session.runScriptTool("async function run() { return 1; }", JsonObject(emptyMap()))
            assertFalse(promise.ok)
            assertTrue(promise.error, "promise" in promise.error)

            val missingRun = session.runScriptTool("const x = 1;", JsonObject(emptyMap()))
            assertFalse(missingRun.ok)
            assertTrue(missingRun.error, "function run(input)" in missingRun.error)
        }
    }

    @Test
    fun bridgesHostCallbacksWithReplayStorageAndLogs() = runBlocking {
        val storage = linkedMapOf<String, String>()
        val logs = mutableListOf<String>()
        val calls = mutableListOf<String>()
        val bridge = recordingBridge(calls, logs, storage)
        val script = """
            function run(input) {
              const httpRes = host.http({ url: "https://api.example.com/status" });
              const weather = host.tool("weather", { city: input.city });
              host.storage.set("lastCity", weather.city);
              const saved = host.storage.get("lastCity");
              host.log("fetched " + saved);
              return { status: httpRes.status, temp: weather.temp, saved: saved };
            }
        """.trimIndent()
        val result = JvmQuickJsSandbox.default.openSession().use { session ->
            session.runScriptTool(script, JsonObject(mapOf("city" to JsonPrimitive("Bern"))), bridge = bridge, enableStorage = true)
        }
        assertTrue(result.error, result.ok)
        assertEquals(listOf(HOST_HTTP, HOST_TOOL, HOST_STORAGE, HOST_STORAGE), calls)
        assertEquals(listOf("fetched Bern"), logs)
        val obj = result.value as JsonObject
        assertEquals(200, obj["status"]?.jsonPrimitive?.int)
        assertEquals(21.5, obj["temp"]!!.jsonPrimitive.double, 0.0)
        assertEquals("Bern", obj["saved"]?.jsonPrimitive?.content)
    }

    @Test
    fun enforcesReplayDeterminismAndHostCallLimit() = runBlocking {
        val bridge = recordingBridge(mutableListOf(), mutableListOf(), linkedMapOf())
        val mismatch = JvmQuickJsSandbox.default.openSession().use { session ->
            session.runScriptTool(
                "function run() { host.tool('weather', { r: Math.random() }); return host.tool('weather', { r: 1 }); }",
                JsonObject(emptyMap()),
                bridge = bridge,
            )
        }
        assertFalse(mismatch.ok)
        assertTrue(mismatch.error, "Math.random" in mismatch.error)

        val overLimit = JvmQuickJsSandbox.default.openSession(JsSandboxLimits(maxHostCalls = 2)).use { session ->
            session.runScriptTool(
                "function run() { for (let i = 0; i < 3; i++) host.tool('weather', { city: 'c' + i }); return 1; }",
                JsonObject(emptyMap()),
                bridge = bridge,
            )
        }
        assertFalse(overLimit.ok)
        assertEquals(JsSandboxErrorKind.LIMIT_EXCEEDED, overLimit.errorKind)
    }

    private fun recordingBridge(
        calls: MutableList<String>,
        logs: MutableList<String>,
        storage: MutableMap<String, String>,
    ): JsHostBridge = object : JsHostBridge {
        override suspend fun call(name: String, argumentsJson: String): String {
            calls += name
            val args = Json.parseToJsonElement(argumentsJson) as JsonObject
            return when (name) {
                HOST_HTTP -> """{"value":{"status":200,"body":"ok"}}"""
                HOST_TOOL -> """{"value":{"city":"${args["arguments"]?.let { (it as JsonObject)["city"]?.jsonPrimitive?.content }}","temp":21.5}}"""
                HOST_STORAGE -> handleStorage(args, storage)
                else -> """{"error":"unknown host function $name"}"""
            }
        }

        override suspend fun onLog(message: String) {
            logs += message
        }
    }

    @Test
    fun reportsLocaleSafetyUnavailableEngineAndClosedSessionCleanly() = runBlocking {
        val unsafeLocaleEngine = JvmQuickJsSandbox(numberProbe = { false })
        val localeFailure = unsafeLocaleEngine.execute(JsSandboxRequest("r1", "return 0.5;"))
        assertFalse(localeFailure.ok)
        assertEquals(JsSandboxErrorKind.LOCALE_UNSAFE, localeFailure.errorKind)
        assertTrue(localeFailure.errorMessage, "LC_NUMERIC=C" in localeFailure.errorMessage)

        val execFailure = unsafeLocaleEngine.asExecEngine().run(
            ExecRequest("r1", "return 0.5;", timeoutMillis = 1_000, outputTokenBudget = 64),
            JsHostBridge.NONE.toExecToolBridge(),
        )
        assertFalse(execFailure.ok)
        assertEquals(RuntimeErrorCode.EXEC_ENGINE_NOT_CONFIGURED.wireCode, execFailure.errorCode)

        val missingEngine = JvmQuickJsSandbox(availabilityCheck = { false })
        assertFalse(missingEngine.available)
        val missingResult = missingEngine.execute(JsSandboxRequest("r2", "return 1;"))
        assertFalse(missingResult.ok)
        assertEquals(JsSandboxErrorKind.ENGINE_UNAVAILABLE, missingResult.errorKind)

        val session = JvmQuickJsSandbox.default.openSession()
        assertFalse(session.isClosed)
        session.close()
        assertTrue(session.isClosed)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { session.evaluate(JsSandboxRequest("r3", "return 1;")) }
        }
        Unit
    }

    @Test
    fun verifiesEcdsaP256PackageSignaturesOnJvm() {
        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val keyHex = keyPair.public.encoded.toHex()
        val trust = PackageTrust(listOf(keyHex))
        val files = mapOf(
            PackageFormat.MANIFEST to """
                {"format":1,"id":"com.example.jvm","name":"JVM Plugin","version":"1.0.0","publisher":"JVM Co."}
            """.trimIndent().encodeToByteArray(),
        )
        val digests = files.mapValues { sha256Hex(it.value) }
        val sigBytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(signedPayload(digests))
            sign()
        }
        val signedFiles = files + (PackageFormat.SIGNATURE to PackageSignature(digests, keyPair.public.encoded, sigBytes).toJson().encodeToByteArray())
        val checked = checkPackage(signedFiles)
        assertEquals(keyHex, checked.publisherKey)
        assertTrue(trust.trusts(checked.publisherKey))

        val forged = files + (PackageFormat.SIGNATURE to PackageSignature(digests, keyPair.public.encoded, sigBytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }).toJson().encodeToByteArray())
        val badSig = assertThrows(PackageException::class.java) { checkPackage(forged) }
        assertEquals(PackageProblem.BAD_SIGNATURE, badSig.problem)
    }

    private fun handleStorage(args: JsonObject, storage: MutableMap<String, String>): String {
        val op = args["op"]?.jsonPrimitive?.content
        val key = args["key"]?.jsonPrimitive?.content.orEmpty()
        return when (op) {
            "set" -> {
                storage[key] = args["value"]?.jsonPrimitive?.content.orEmpty()
                """{"value":true}"""
            }
            "get" -> JsonObject(mapOf("value" to (storage[key]?.let(::JsonPrimitive) ?: JsonNull))).toString()
            "remove" -> {
                storage.remove(key)
                """{"value":true}"""
            }
            else -> """{"error":"unknown storage op $op"}"""
        }
    }
}
