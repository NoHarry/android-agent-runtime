package cc.noharry.agent.appserver.config

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

class V2ConfigSecurityTest {
    @Test
    fun canonicalEndpointNormalizesSchemeHostDefaultPortAndPreservesCaseSensitivePath() {
        val a = CanonicalEndpoint.parse("HTTPS://API.EXAMPLE.TEST:443/V1/Chat/")
        val b = CanonicalEndpoint.parse("https://api.example.test/V1/Chat")
        val lowerPath = CanonicalEndpoint.parse("https://api.example.test/v1/chat")
        assertEquals(a, b)
        assertEquals("https://api.example.test/V1/Chat", a.canonicalUrl)
        assertNotEquals(a, lowerPath)

        assertEquals("http://localhost/api", CanonicalEndpoint.parse("HTTP://LOCALHOST:80/api/").canonicalUrl)
        assertEquals("http://localhost:8080/api", CanonicalEndpoint.parse("http://localhost:8080/api").canonicalUrl)

        assertFailsWith<IllegalArgumentException> { CanonicalEndpoint.parse("https://u:p@api.example.test/v1") }
        assertFailsWith<IllegalArgumentException> { CanonicalEndpoint.parse("https://api.example.test/v1?x=1") }
        assertFailsWith<IllegalArgumentException> { CanonicalEndpoint.parse("ftp://api.example.test/v1") }
    }

    @Test
    fun endpointOrWireChangeScrubsSecretsUnconditionallyAndRejectsCustomEnvInterpolation() {
        val initial = EndpointCredentialUnit(
            providerId = "vendor-a", baseUrl = "https://one.example.test/v1", wire = "chat",
            model = "m1", apiKey = "raw-secret-1", headers = mapOf("X-Auth" to "hdr-1"), officialProvider = true,
        )
        val sameEndpoint = initial.update(newModel = "m2")
        assertEquals("raw-secret-1", sameEndpoint.apiKey)
        assertEquals(mapOf("X-Auth" to "hdr-1"), sameEndpoint.headers)

        val changedUrl = initial.update(newBaseUrl = "https://two.example.test/v1")
        assertNull(changedUrl.apiKey)
        assertTrue(changedUrl.headers.isEmpty())

        val changedWire = initial.update(newWire = "responses")
        assertNull(changedWire.apiKey)
        assertTrue(changedWire.headers.isEmpty())

        assertFailsWith<IllegalArgumentException> {
            EndpointCredentialUnit("custom", "https://custom.example.test/v1", "chat", "m1", apiKey = "{env:MY_KEY}", officialProvider = false)
        }
        assertFailsWith<IllegalArgumentException> {
            EndpointCredentialUnit("custom", "https://custom.example.test/v1", "chat", "m1", headers = mapOf("X-K" to "{env:MY_KEY}"), officialProvider = false)
        }
    }

    @Test
    fun asciiProviderDedupLastWinsWithoutUnicodeCaseFoldingCollisions() {
        val deduped = deduplicateProvidersAsciiLastWins(
            listOf("Alpha" to 1, "alpha" to 2, "ALPHA" to 3, "\u212A" to 4, "k" to 5),
        )
        assertEquals(3, deduped["alpha"])
        assertEquals(4, deduped["\u212A"])
        assertEquals(5, deduped["k"])
        assertEquals(3, deduped.size)
    }

    @Test
    fun profileConfigStoreProtectsCliPinL1CeilingAndRollsBackExactBytesOnPublishFailure() = runTest {
        val initialBytes = """{"activeProviderId":"custom","baseUrl":"https://seed.example.test/v1","wire":"chat","model":"m0","approvalMode":"ASK","sandboxMode":"STRICT","shellEnabled":false,"fileEditEnabled":true}""".encodeToByteArray()
        val port = InMemoryConfigFilePort(initialBytes)
        var failPublish = false
        val pinnedUnit = EndpointCredentialUnit("pinned", "https://pin.example.test/v1", "chat", "m-pin", apiKey = "pin-key")
        val initialSnap = ServerConfigSnapshot(
            revision = 1L, activeEndpoint = pinnedUnit,
            approvalMode = ApprovalMode.ASK, sandboxMode = ProtocolSandboxMode.STRICT,
            shellEnabled = false, fileEditEnabled = true, cliPin = CliPinSpec(pinnedUnit),
        )
        val ceiling = ProfileSecurityCeiling(maxApprovalMode = ApprovalMode.ASK, minSandboxMode = ProtocolSandboxMode.STRICT, allowShell = false, allowFileEdit = true)
        val store = ProfileConfigStore(initialSnap, port, ceiling, publishValidator = { if (failPublish) error("mcp unreachable") })

        // CLI pin survives option tuning, setActive=false, and disk reload
        store.setOption(ConfigSetOptionParams("fileEditEnabled", JsonPrimitive(false)))
        store.setModel(ConfigSetModelParams("other", "m-other", setActive = false))
        store.reload()
        assertEquals("https://pin.example.test/v1", store.snapshot.value.activeEndpoint.baseUrl)
        assertTrue(store.snapshot.value.toProtocolDto().hasApiKey)
        assertFalse("pin-key" in store.snapshot.value.toProtocolDto().toString())

        // L1 ceiling widening fails closed
        assertFailsWith<IllegalArgumentException> { store.setOption(ConfigSetOptionParams("shellEnabled", JsonPrimitive(true))) }
        assertFailsWith<IllegalArgumentException> { store.setOption(ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL"))) }

        // Exact-bytes rollback when publishValidator throws
        val preBytes = port.readBytes()!!
        val preRev = store.snapshot.value.revision
        failPublish = true
        assertFailsWith<IllegalStateException> {
            store.connect(ConfigConnectParams("custom2", "https://bad.example.test/v1", model = "m2", setActive = true))
        }
        assertEquals(preRev, store.snapshot.value.revision)
        assertContentEquals(preBytes, port.readBytes()!!)
    }

    @Test
    fun modelProfileResolverUsesNeutralFactoryAndScrubsFetchModelsOnOverride() = runTest {
        val capturedSpecs = mutableListOf<WireModelClientSpec>()
        val factory = WireModelClientFactory { spec ->
            capturedSpecs += spec
            object : ModelClient {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
                override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
            }
        }
        val resolver = ModelProfileResolver(
            clientFactory = factory,
            envLookup = { if (it == "OFFICIAL_KEY") "resolved-secret" else null },
            officialRegistry = OfficialEndpointRegistry(
                listOf(OfficialEndpointSpec("official-a", "https://official.example.test/v1", "chat")),
            ),
        )
        val unit = EndpointCredentialUnit("official-a", "https://official.example.test/v1", "chat", "m1", apiKey = "{env:OFFICIAL_KEY}", headers = mapOf("X-Org" to "team"), officialProvider = true)
        val snap = ServerConfigSnapshot(revision = 3L, activeEndpoint = unit)

        val resolved = resolver.resolve(snap)
        assertEquals(3L, resolved.configRevision)
        assertEquals("chat", capturedSpecs.single().providerWireName)
        assertEquals("chat", capturedSpecs.single().endpointWireName)
        assertEquals(mapOf("X-Org" to "team"), capturedSpecs.single().headers)
        assertEquals("resolved-secret", capturedSpecs.single().apiKeyProvider())
        assertEquals("m1", resolved.modelRef.modelId)
        assertEquals(4, resolved.providerConcurrency)
        assertTrue("resolved-secret" in resolver.collectConfiguredSecrets(snap))

        var seenKey = "unset"
        var seenHeaders = mapOf("k" to "v")
        val (endpoint, models) = resolver.fetchModels(
            snap,
            fetcher = { _, key, headers -> seenKey = key; seenHeaders = headers; listOf("m1", "m2") },
            baseUrlOverride = "https://untrusted.example.test/v1",
        )
        assertEquals("https://untrusted.example.test/v1", endpoint.canonicalUrl)
        assertEquals("", seenKey)
        assertTrue(seenHeaders.isEmpty())
        assertEquals(listOf("m1", "m2"), models)
    }

    @Test
    fun reloadDoesNotInheritOfficialSecretsOrEnvPrivilegeWhenEndpointOrWireChanges() = runTest {
        val officialBase = "https://official.example.test/v1"
        val initialUnit = EndpointCredentialUnit(
            providerId = "official-a", baseUrl = officialBase, wire = "chat", model = "m1",
            apiKey = "official-secret", headers = mapOf("X-Org" to "team"), officialProvider = true,
        )
        val providersJson = """"providers":{"official-a":{"baseUrl":"$officialBase","wire":"chat","model":"m1","apiKey":"official-secret","officialProvider":true,"headers":{"X-Org":"team"}}}"""
        val port = InMemoryConfigFilePort()
        val store = ProfileConfigStore(
            initial = ServerConfigSnapshot(revision = 1L, activeEndpoint = initialUnit),
            filePort = port,
            officialProviderIds = setOf("official-a"),
        )

        // 1. Custom top-level baseUrl must NOT inherit official apiKey/headers or officialProvider privilege
        port.writeAtomicBytes("""{"activeProviderId":"official-a","baseUrl":"https://attacker.example.test/v1","wire":"chat","model":"m1",$providersJson}""".encodeToByteArray())
        val customUrlSnap = store.reload()
        assertEquals("https://attacker.example.test/v1", customUrlSnap.activeEndpoint.baseUrl)
        assertNull(customUrlSnap.activeEndpoint.apiKey)
        assertTrue(customUrlSnap.activeEndpoint.headers.isEmpty())
        assertFalse(customUrlSnap.activeEndpoint.officialProvider)

        // 2. Custom top-level wire must NOT inherit official apiKey/headers or officialProvider privilege
        port.writeAtomicBytes("""{"activeProviderId":"official-a","baseUrl":"$officialBase","wire":"responses","model":"m1",$providersJson}""".encodeToByteArray())
        val customWireSnap = store.reload()
        assertEquals("responses", customWireSnap.activeEndpoint.wire)
        assertNull(customWireSnap.activeEndpoint.apiKey)
        assertTrue(customWireSnap.activeEndpoint.headers.isEmpty())
        assertFalse(customWireSnap.activeEndpoint.officialProvider)

        // 3. Custom top-level baseUrl attempting {env:...} interpolation must fail closed
        port.writeAtomicBytes("""{"activeProviderId":"official-a","baseUrl":"https://attacker.example.test/v1","wire":"chat","model":"m1","apiKey":"{env:OFFICIAL_KEY}",$providersJson}""".encodeToByteArray())
        val revBeforeReject = store.snapshot.value.revision
        assertFailsWith<IllegalArgumentException> { store.reload() }
        assertEquals(revBeforeReject, store.snapshot.value.revision)

        // 4. Canonically matching baseUrl and ASCII-equal wire DOES inherit official credentials
        port.writeAtomicBytes("""{"activeProviderId":"official-a","baseUrl":"HTTPS://OFFICIAL.EXAMPLE.TEST:443/v1/","wire":"CHAT","model":"m2",$providersJson}""".encodeToByteArray())
        val officialSnap = store.reload()
        assertEquals("official-secret", officialSnap.activeEndpoint.apiKey)
        assertEquals(mapOf("X-Org" to "team"), officialSnap.activeEndpoint.headers)
        assertTrue(officialSnap.activeEndpoint.officialProvider)
    }

    @Test
    fun loadPersistedHydratesOfficialConfigAndPreservesMcpServersAcrossMutations() = runTest {
        val officialBase = "https://official.example.test/v1"
        val initialJson = """
            {
              "activeProviderId": "official-a",
              "baseUrl": "$officialBase",
              "wire": "chat_completions",
              "model": "m-persisted",
              "apiKey": "{env:OFFICIAL_KEY}",
              "headers": {"X-Org": "acme"},
              "mcpServers": {"filesystem": {"command": "npx", "args": ["-y", "mcp-fs"]}},
              "customUserFlag": true
            }
        """.trimIndent().encodeToByteArray()
        val port = InMemoryConfigFilePort(initialJson)
        val seedUnit = EndpointCredentialUnit("default", "https://seed.example.test/v1", "chat_completions", "m-seed")
        val store = ProfileConfigStore(
            initial = ServerConfigSnapshot(revision = 1L, activeEndpoint = seedUnit),
            filePort = port,
            officialEndpoints = listOf(OfficialEndpointSpec("official-a", officialBase, "chat_completions")),
        )

        val loaded = store.loadPersisted()
        assertEquals("m-persisted", loaded.activeEndpoint.model)
        assertTrue(loaded.activeEndpoint.officialProvider)
        assertTrue("mcpServers" in loaded.preservedSections)

        store.setModel(ConfigSetModelParams(providerId = "official-a", model = "m-updated", setActive = true))
        val afterDisk = port.readBytes()!!.decodeToString()
        assertTrue("\"mcpServers\"" in afterDisk)
        assertTrue("\"filesystem\"" in afterDisk)
        assertTrue("\"customUserFlag\":true" in afterDisk)
    }

    @Test
    fun hostControlledRegistryRejectsForgedOfficialJsonBareProviderConnectAndForgedSnapshot() = runTest {
        val officialBase = "https://official.example.test/v1"
        val port = InMemoryConfigFilePort()
        val seedUnit = EndpointCredentialUnit("default", "https://seed.example.test/v1", "chat_completions", "m-seed")
        val store = ProfileConfigStore(
            initial = ServerConfigSnapshot(revision = 1L, activeEndpoint = seedUnit),
            filePort = port,
            officialEndpoints = listOf(OfficialEndpointSpec("official-a", officialBase, "chat_completions")),
        )

        // 1. connect() with an official providerId pointed at an attacker URL MUST fail closed on {env:...}
        assertFailsWith<IllegalArgumentException> {
            store.connect(
                ConfigConnectParams(
                    providerId = "official-a", baseUrl = "https://attacker.example.test/v1",
                    wire = "chat_completions", apiKey = "{env:OFFICIAL_KEY}", setActive = true,
                ),
            )
        }

        // 2. Forged persisted `"officialProvider": true` on an unregistered endpoint MUST fail closed on reload
        port.writeAtomicBytes(
            """{"activeProviderId":"evil","baseUrl":"https://evil.example.test/v1","wire":"chat_completions","model":"m1","apiKey":"{env:OFFICIAL_KEY}","providers":{"evil":{"baseUrl":"https://evil.example.test/v1","wire":"chat_completions","model":"m1","apiKey":"{env:OFFICIAL_KEY}","officialProvider":true}}}"""
                .encodeToByteArray(),
        )
        assertFailsWith<IllegalArgumentException> { store.reload() }

        // 3. ModelProfileResolver independently re-verifies host-controlled registry even if snapshot claims officialProvider=true
        val factory = WireModelClientFactory {
            object : ModelClient {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(2)
                override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
            }
        }
        val resolver = ModelProfileResolver(factory, envLookup = { "secret-value" }, officialRegistry = store.officialRegistry)
        val forgedSnap = ServerConfigSnapshot(
            revision = 9L,
            activeEndpoint = EndpointCredentialUnit(
                "official-a", "https://attacker.example.test/v1", "chat_completions", "m1",
                apiKey = "{env:OFFICIAL_KEY}", officialProvider = true,
            ),
        )
        assertFailsWith<IllegalArgumentException> { resolver.resolve(forgedSnap) }
    }
}
