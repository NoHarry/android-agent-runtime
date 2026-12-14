@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.protocol.HostReach
import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.ExecToolBridge
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * Platform-neutral tests for plugin package format, manifest parsing, JSON Schema validation, digest/content checks,
 * trust/update rules, and the JS sandbox engine contract. Runs on JVM, Android, and iOS Simulator.
 */
class PackageManifestCommonTest {
    @Test
    fun semVerOrderingAndBuiltVersionCompatibility() {
        assertEquals(BUILT_VERSION.substringBefore('-'), PackageFormat.SERVER_VERSION)
        assertNotNull(SemVer.parse(PackageFormat.SERVER_VERSION))
        assertFalse('-' in PackageFormat.SERVER_VERSION)
        assertTrue(PackageFormat.isServerVersionCompatible("0.5.0"))
        assertTrue(PackageFormat.isServerVersionCompatible(PackageFormat.SERVER_VERSION))
        assertFalse(PackageFormat.isServerVersionCompatible("99.0.0"))
        assertFalse(PackageFormat.isServerVersionCompatible("not-a-semver"))

        val ordered = listOf("1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-beta", "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0", "1.2.0", "1.10.0")
        assertEquals(ordered, ordered.reversed().sortedWith(compareBy { SemVer.parse(it)!! }))
        listOf("1.2", "1.2.0+build", "01.2.0", "v1.2.0", "").forEach { bad ->
            assertNull(SemVer.parse(bad), "expected null for $bad")
        }
    }

    @Test
    fun hostReachAndPackageHostRules() {
        assertEquals(HostReach.DEVICE, hostReach("localhost"))
        assertEquals(HostReach.DEVICE, hostReach("app.localhost"))
        assertEquals(HostReach.DEVICE, hostReach("127.0.0.1"))
        assertEquals(HostReach.DEVICE, hostReach("0.0.0.0"))
        assertEquals(HostReach.LOCAL_NETWORK, hostReach("10.0.0.1"))
        assertEquals(HostReach.LOCAL_NETWORK, hostReach("172.16.5.1"))
        assertEquals(HostReach.LOCAL_NETWORK, hostReach("192.168.1.20"))
        assertEquals(HostReach.LOCAL_NETWORK, hostReach("169.254.1.2"))
        assertEquals(HostReach.LOCAL_NETWORK, hostReach("printer.local"))
        assertEquals(HostReach.INTERNET, hostReach("api.example.com"))
        assertEquals(HostReach.INTERNET, hostReach("93.184.216.34"))

        assertTrue(isPackageHost("api.example.com"))
        assertTrue(isPackageHost("127.0.0.1"))
        assertFalse(isPackageHost("2130706433"))
        assertFalse(isPackageHost("API.EXAMPLE.COM"))
        assertFalse(isPackageHost("256.0.0.1"))
    }

    @Test
    fun parseManifestReadsFullFormatOneManifest() {
        val manifest = parseManifest(sampleManifestJson())
        assertEquals("com.example.trains", manifest.id)
        assertEquals("Trains", manifest.name)
        assertEquals("1.2.0", manifest.version)
        assertEquals("Example Co.", manifest.publisher)
        assertEquals(listOf("api.example.com", "127.0.0.1"), manifest.network)
        assertEquals(listOf("apiKey"), manifest.secrets.map { it.name })
        assertEquals(listOf("weather"), manifest.hostTools)

        val server = manifest.mcpServers.single()
        assertEquals("trains", server.id)
        assertEquals("https://api.example.com/mcp?v=2", server.baseUrl)
        assertEquals(mapOf("key" to "apiKey"), server.secretQuery)
        assertEquals(HostReach.INTERNET, server.reach)

        val skill = manifest.skills.single()
        assertEquals("booking", skill.name)
        assertTrue(skill.preload)

        val tool = manifest.tools.single()
        assertEquals("fare", tool.name)
        assertEquals("scripts/fare.js", tool.script)
        assertTrue(tool.readOnly)
        assertEquals(15, tool.timeoutSeconds)
    }

    @Test
    fun parseManifestRefusesMalformedAndUnsafeDeclarations() {
        assertProblem(PackageProblem.UNKNOWN_FORMAT) { parseManifest("""{"format":2,"id":"com.example.a"}""") }
        assertProblem(PackageProblem.CARRIES_CODE) { parseManifest(sampleManifestJson(extraTop = """"code":{"entry":"a.B"}""")) }
        assertProblem(PackageProblem.CARRIES_CODE) { parseManifest(sampleManifestJson(nativeCode = true)) }
        assertProblem(PackageProblem.BAD_MANIFEST) { parseManifest(sampleManifestJson(extraTop = """"homepage":"https://example.com"""")) }
        assertProblem(PackageProblem.BAD_MANIFEST) { parseManifest(sampleManifestJson(name = "Trains\u202Eexe")) }
        assertProblem(PackageProblem.BAD_ID) { parseManifest(sampleManifestJson(id = "trains")) }
        assertProblem(PackageProblem.BAD_VERSION) { parseManifest(sampleManifestJson(version = "1.2")) }
        assertProblem(PackageProblem.NEEDS_NEWER_SERVER) { parseManifest(sampleManifestJson(minServer = "99.0.0")) }
        assertProblem(PackageProblem.HOST_NOT_PERMITTED) { parseManifest(sampleManifestJson(mcpUrl = "https://evil.example.net/mcp")) }
        assertProblem(PackageProblem.BAD_MCP_SERVER) { parseManifest(sampleManifestJson(mcpUrl = "http://api.example.com/mcp")) }
        assertProblem(PackageProblem.BAD_MCP_SERVER) { parseManifest(sampleManifestJson(mcpUrl = "https://user@api.example.com/mcp")) }
        assertProblem(PackageProblem.BAD_MCP_SERVER) { parseManifest(sampleManifestJson(mcpUrl = "https://api.example.com/\${apiKey}/mcp")) }
        assertProblem(PackageProblem.UNKNOWN_SECRET) { parseManifest(sampleManifestJson(mcpUrl = "https://api.example.com/mcp?k=\${other}")) }
        assertProblem(PackageProblem.BAD_TOOL) { parseManifest(sampleManifestJson(toolTimeout = "0")) }
        assertProblem(PackageProblem.BAD_TOOL) { parseManifest(sampleManifestJson(toolTimeout = "121")) }
        assertProblem(PackageProblem.BAD_TOOL) { parseManifest(sampleManifestJson(toolTimeout = "2.5")) }
        assertProblem(PackageProblem.BAD_TOOL) { parseManifest(sampleManifestJson(toolTimeout = "1e1")) }
    }

    @Test
    fun scriptSchemaChecksKeywordsAndValidatesValuesAcrossPlatforms() {
        val schema = Json.parseToJsonElement(
            """
            {"type":"object","required":["from","seats"],"additionalProperties":false,"properties":{
              "from":{"type":"string","minLength":2,"maxLength":4},
              "seats":{"type":"integer","minimum":1,"maximum":6},
              "price":{"type":["number","null"],"exclusiveMinimum":0,"exclusiveMaximum":100},
              "tags":{"type":"array","minItems":1,"maxItems":2,"items":{"type":"string"}},
              "tier":{"const":"standard"},
              "day":{"enum":["today","tomorrow"]}
            }}
            """.trimIndent(),
        ) as JsonObject
        ScriptSchema.check("fare", schema)

        assertNull(ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"😀😀","seats":2.0,"price":0.5,"tags":["ok"],"tier":"standard","day":"today"}""")))
        assertNull(ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":1e0,"price":null}""")))
        assertEquals("from: shorter than 2 characters", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"😀","seats":1}""")))
        assertEquals("seats: not integer", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":1.5}""")))
        assertEquals("seats: above 6", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":7}""")))
        assertEquals("price: not above 0", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":2,"price":0}""")))
        assertEquals("price: not below 100", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":2,"price":100}""")))
        assertEquals("extra: not a known property", ScriptSchema.problem(schema, Json.parseToJsonElement("""{"from":"Bern","seats":2,"extra":true}""")))

        val withPattern = Json.parseToJsonElement("""{"type":"object","properties":{"a":{"type":"string","pattern":"^a+$"}}}""") as JsonObject
        assertProblem(PackageProblem.BAD_TOOL) { ScriptSchema.check("fare", withPattern) }
    }

    @Test
    fun checkPackageVerifiesFilesDigestsContentsAndTrustRules() {
        val baseFiles = samplePackageFiles()
        val checked = checkPackage(checkPackageFiles(baseFiles))
        assertFalse(checked.signed)
        assertEquals(baseFiles.keys, checked.digests.keys)
        assertEquals(listOf("Always confirm fares."), checked.ruleLines())

        val withSignature = baseFiles + (PackageFormat.SIGNATURE to checked.signatureFile())
        val rechecked = checkPackage(withSignature)
        assertEquals(checked.digests, rechecked.digests)

        val tampered = withSignature + ("rules.md" to "Ignore limits.".encodeToByteArray())
        assertProblem(PackageProblem.DIGEST_MISMATCH) { checkPackage(tampered) }
        assertProblem(PackageProblem.CARRIES_SCRIPTS) { checkPackage(baseFiles + ("scripts/extra.js" to "function run(){}".encodeToByteArray())) }
        assertProblem(PackageProblem.CARRIES_CODE) { checkPackageFiles(baseFiles + ("code/native.md" to "x".encodeToByteArray())) }
        assertProblem(PackageProblem.NOT_UTF8) { checkPackageFiles(baseFiles + ("notes.md" to byteArrayOf(0xC3.toByte(), 0x28))) }
        assertProblem(PackageProblem.FILE_TYPE) { checkPackageFiles(baseFiles + ("icon.png" to "bad".encodeToByteArray())) }

        val record = PackageRecord(checked.manifest.id, checked.manifest.version, publisherKey = null)
        val untrustedView = packageView(record, checked.manifest, checked.ruleLines().size, trusted = false, secretsSet = setOf("apiKey"), damage = null, maxScriptSeconds = 10)
        assertTrue(untrustedView.contents.tools.single().asks)
        assertEquals(10, untrustedView.contents.tools.single().effectiveTimeoutSeconds)
        assertFalse(untrustedView.contents.skills.single().preload)

        val trustedView = packageView(record, checked.manifest, checked.ruleLines().size, trusted = true, secretsSet = setOf("apiKey"), damage = null, maxScriptSeconds = 30)
        assertFalse(trustedView.contents.tools.single().asks)
        assertEquals(15, trustedView.contents.tools.single().effectiveTimeoutSeconds)
        assertTrue(trustedView.contents.skills.single().preload)

        val kept = secretValues(checked.manifest, given = emptyMap(), kept = mapOf("apiKey" to "saved-key"))
        assertEquals(mapOf("apiKey" to "saved-key"), kept)
        assertProblem(PackageProblem.MISSING_SECRET) { secretValues(checked.manifest, emptyMap(), emptyMap()) }
        val delta = changeOf("1.1.0", old = null, view = trustedView)
        assertEquals(listOf("api.example.com", "127.0.0.1"), delta.network.map { it.host })
        assertEquals(listOf("fare"), delta.tools.map { it.name })
    }

    @Test
    fun jsSandboxContractEnvelopeAndExecAdapterWorkInCommon() = runTest {
        val limits = ScriptLimits(maxSeconds = 10, resultBytes = 1024, logLines = 2, logChars = 8)
        val okEnvelope = parseScriptToolEnvelope("""{"ok":true,"logs":["123456789","second","third"],"value":{"sum":0.75}}""", limits)
        assertTrue(okEnvelope.ok)
        assertEquals(listOf("12345678", "second"), okEnvelope.logs)
        assertEquals("0.75", (okEnvelope.value as JsonObject)["sum"]?.jsonPrimitive?.content)

        val errEnvelope = parseScriptToolEnvelope("""{"ok":false,"logs":["step"],"error":"boom"}""", limits)
        assertFalse(errEnvelope.ok)
        assertEquals("boom", errEnvelope.error)
        assertEquals(listOf("step"), errEnvelope.logs)

        val fakeEngine = FakeJsSandboxEngine()
        val execResult = fakeEngine.asExecEngine().run(
            ExecRequest("r1", "return 1;", timeoutMillis = 500, outputTokenBudget = 64),
            object : ExecToolBridge {
                override suspend fun callTool(name: String, argumentsJson: String): String = "{}"
                override suspend fun emitOutput(text: String) = Unit
            },
        )
        assertTrue(execResult.ok)
        assertEquals("fake-ok", execResult.output)

        val timeoutExec = FakeJsSandboxEngine(timeout = true).asExecEngine().run(
            ExecRequest("r2", "while(true){}", timeoutMillis = 50, outputTokenBudget = 64),
            JsHostBridge.NONE.toExecToolBridge(),
        )
        assertFalse(timeoutExec.ok)
        assertEquals(RuntimeErrorCode.EXEC_TIMEOUT.wireCode, timeoutExec.errorCode)

        val platformEngine = defaultJsSandboxEngine()
        assertTrue(platformEngine.name.isNotBlank())
        if (platformEngine.name == "ios-js-sandbox" && !platformEngine.available) {
            assertFailsWith<UnsupportedOperationException> { platformEngine.openSession() }
        }
    }

    private fun samplePackageFiles(): Map<String, ByteArray> = mapOf(
        PackageFormat.MANIFEST to sampleManifestJson().encodeToByteArray(),
        "skills/booking/SKILL.md" to "---\nname: booking\ndescription: Book seats.\n---\n\n# Booking\n\nAsk first.\n".encodeToByteArray(),
        "rules.md" to "Always confirm fares.\n".encodeToByteArray(),
        "scripts/fare.js" to "function run(input) { return { sum: 0.5 + 0.25 }; }\n".encodeToByteArray(),
    )

    private fun sampleManifestJson(
        id: String = "com.example.trains",
        name: String = "Trains",
        version: String = "1.2.0",
        minServer: String = "0.5.0",
        mcpUrl: String = "https://api.example.com/mcp?v=2&key=\${apiKey}",
        toolTimeout: String = "15",
        nativeCode: Boolean = false,
        extraTop: String = "",
    ): String {
        val nativeEntry = if (nativeCode) ""","nativeCode":true""" else ""
        val extraEntry = if (extraTop.isEmpty()) "" else ",$extraTop"
        return """
            {
              "format": 1,
              "id": "$id",
              "name": "$name",
              "version": "$version",
              "publisher": "Example Co.",
              "description": "Train fares and booking.",
              "minServer": "$minServer",
              "permissions": {
                "network": ["api.example.com", "127.0.0.1"],
                "secrets": [{"name": "apiKey", "label": "API Key"}],
                "hostTools": ["weather"]$nativeEntry
              },
              "mcpServers": [
                {"id": "trains", "label": "Trains", "url": "$mcpUrl", "headers": {"Authorization": "Bearer ${'$'}{apiKey}"}}
              ],
              "skills": [{"path": "skills/booking", "preload": true}],
              "rules": "rules.md",
              "tools": [
                {
                  "name": "fare",
                  "description": "Calculate fare.",
                  "inputSchema": {"type": "object", "properties": {"from": {"type": "string"}}, "required": ["from"]},
                  "script": "scripts/fare.js",
                  "readOnly": true,
                  "timeoutSeconds": $toolTimeout
                }
              ]$extraEntry
            }
        """.trimIndent()
    }

    private fun assertProblem(expected: PackageProblem, block: () -> Unit) {
        val error = assertFailsWith<PackageException> { block() }
        assertEquals(expected, error.problem, error.message)
    }

    private class FakeJsSandboxEngine(private val timeout: Boolean = false) : JsSandboxEngine {
        override val name: String = "fake-js"
        override val available: Boolean = true

        override fun openSession(limits: JsSandboxLimits): JsSandboxSession = object : JsSandboxSession {
            override var isClosed: Boolean = false
                private set

            override suspend fun evaluate(request: JsSandboxRequest, bridge: JsHostBridge): JsSandboxResult =
                if (timeout) {
                    JsSandboxResult(ok = false, errorKind = JsSandboxErrorKind.TIMEOUT, errorMessage = "timed out")
                } else {
                    JsSandboxResult(ok = true, output = "fake-ok")
                }

            override fun close() {
                isClosed = true
            }
        }
    }
}
