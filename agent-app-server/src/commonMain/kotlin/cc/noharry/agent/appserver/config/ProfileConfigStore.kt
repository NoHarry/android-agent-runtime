package cc.noharry.agent.appserver.config

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Injectable atomic byte persistence port for `ProfileConfigStore` (pure KMP; zero platform file handles). */
internal interface ConfigFilePort {
    suspend fun readBytes(): ByteArray?
    suspend fun writeAtomicBytes(bytes: ByteArray)
}

/** In-memory [ConfigFilePort] for unit tests and ephemeral hosts. */
internal class InMemoryConfigFilePort(initialBytes: ByteArray? = null) : ConfigFilePort {
    private val mutex = Mutex()
    private var content: ByteArray? = initialBytes?.copyOf()
    var failNextWrite: Boolean = false

    override suspend fun readBytes(): ByteArray? = mutex.withLock { content?.copyOf() }

    override suspend fun writeAtomicBytes(bytes: ByteArray) = mutex.withLock {
        if (failNextWrite) {
            failNextWrite = false
            throw IllegalStateException("Injected config write failure.")
        }
        content = bytes.copyOf()
    }
}

/** Named provider profile stored in `ServerConfigSnapshot`. */
internal data class ProviderProfileEntry(
    val id: String,
    val baseUrl: String,
    val wire: String,
    val model: String,
    val apiKey: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val officialProvider: Boolean = false,
) {
    fun toUnit(): EndpointCredentialUnit = EndpointCredentialUnit(id, baseUrl, wire, model, apiKey, headers, officialProvider)
}

/** Immutable CLI-pinned endpoint specification protected against reloads, tuning, and `setActive=false` (`BC-6`). */
internal data class CliPinSpec(val unit: EndpointCredentialUnit)

/** Outer L1 profile policy ceiling that disk reloads and RPC options can never widen (`BC-6`). */
internal data class ProfileSecurityCeiling(
    val maxApprovalMode: ApprovalMode = ApprovalMode.APPROVE_ALL,
    val minSandboxMode: ProtocolSandboxMode = ProtocolSandboxMode.OFF,
    val allowShell: Boolean = true,
    val allowFileEdit: Boolean = true,
) {
    fun validate(approval: ApprovalMode, sandbox: ProtocolSandboxMode, shell: Boolean, fileEdit: Boolean) {
        require(approval.ordinal <= maxApprovalMode.ordinal) {
            "Approval mode $approval widens L1 ceiling $maxApprovalMode."
        }
        require(sandbox.ordinal <= minSandboxMode.ordinal) {
            "Sandbox mode $sandbox widens L1 ceiling $minSandboxMode."
        }
        require(!shell || allowShell) { "Enabling shell widens L1 ceiling." }
        require(!fileEdit || allowFileEdit) { "Enabling file edit widens L1 ceiling." }
    }
}

/** Immutable host configuration snapshot swapped atomically without ever closing `SessionStore` or `DefaultAgentRuntime`. */
internal data class ServerConfigSnapshot(
    val revision: Long,
    val activeEndpoint: EndpointCredentialUnit,
    val providers: Map<String, ProviderProfileEntry> = emptyMap(),
    val approvalMode: ApprovalMode = ApprovalMode.ASK,
    val sandboxMode: ProtocolSandboxMode = ProtocolSandboxMode.AUTO,
    val shellEnabled: Boolean = true,
    val fileEditEnabled: Boolean = true,
    val reasoningEffort: String? = null,
    val cliPin: CliPinSpec? = null,
    val preservedSections: Map<String, JsonElement> = emptyMap(),
) {
    val activeProviderId: String get() = activeEndpoint.providerId

    fun toProtocolDto(): ConfigSnapshotDto = ConfigSnapshotDto(
        revision = revision,
        providerId = activeEndpoint.providerId,
        model = activeEndpoint.model,
        baseUrl = activeEndpoint.baseUrl,
        wire = activeEndpoint.wire,
        canonicalEndpoint = activeEndpoint.canonicalEndpoint.canonicalUrl,
        approvalMode = approvalMode,
        sandboxMode = sandboxMode,
        shellEnabled = shellEnabled,
        fileEditEnabled = fileEditEnabled,
        hasApiKey = !activeEndpoint.apiKey.isNullOrBlank(),
        headerKeys = activeEndpoint.headers.keys.sorted(),
        cliPinned = cliPin != null,
        reasoningEffort = reasoningEffort,
    )
}

/**
 * Coroutine-safe staged configuration store enforcing `BC-6`:
 * atomic `(baseUrl, apiKey, headers)` unit with secret scrub on endpoint/protocol switch,
 * CLI-pin survival, ASCII last-wins provider dedup, L1 ceiling monotonicity, and exact-bytes rollback.
 */
internal class ProfileConfigStore(
    initial: ServerConfigSnapshot,
    private val filePort: ConfigFilePort = InMemoryConfigFilePort(),
    private val ceiling: ProfileSecurityCeiling = ProfileSecurityCeiling(),
    officialProviderIds: Set<String> = emptySet(),
    officialEndpoints: Collection<OfficialEndpointSpec> = emptyList(),
    private val publishValidator: suspend (ServerConfigSnapshot) -> Unit = {},
) {
    internal val officialRegistry: OfficialEndpointRegistry =
        buildOfficialRegistry(initial, officialProviderIds, officialEndpoints)
    private val mutex = Mutex()
    private val state = MutableStateFlow(applyPinAndValidate(initial))
    val snapshot: StateFlow<ServerConfigSnapshot> = state.asStateFlow()

    /** Hydrates persisted config from [filePort] at startup if present, preserving CLI pin, L1 ceiling, and `mcpServers`. */
    suspend fun loadPersisted(): ServerConfigSnapshot = reload()

    suspend fun setOption(params: ConfigSetOptionParams): ServerConfigSnapshot = mutate { cur ->
        val next = when (params.key) {
            "approvalMode" -> cur.copy(approvalMode = ApprovalMode.valueOf(params.value.jsonPrimitive.content))
            "sandboxMode" -> cur.copy(sandboxMode = ProtocolSandboxMode.valueOf(params.value.jsonPrimitive.content))
            "shellEnabled" -> cur.copy(shellEnabled = params.value.jsonPrimitive.booleanOrNull ?: error("Expected boolean."))
            "fileEditEnabled" -> cur.copy(fileEditEnabled = params.value.jsonPrimitive.booleanOrNull ?: error("Expected boolean."))
            "reasoning", "reasoningEffort" -> cur.copy(reasoningEffort = parseReasoningOption(params.value))
            else -> throw IllegalArgumentException("Unknown config option '${params.key}'.")
        }
        applyPinAndValidate(next.copy(revision = cur.revision + 1L))
    }

    suspend fun setModel(params: ConfigSetModelParams): ServerConfigSnapshot = mutate { cur ->
        val rawPid = params.providerId?.let(::asciiLowercase) ?: cur.activeProviderId
        val existing = cur.providers[rawPid]
        if (!params.setActive) {
            val updated = if (existing != null) existing.copy(model = params.model) else {
                val baseUrl = cur.activeEndpoint.baseUrl
                val wire = cur.activeEndpoint.wire
                ProviderProfileEntry(
                    id = rawPid, baseUrl = baseUrl, wire = wire, model = params.model,
                    officialProvider = officialRegistry.isOfficial(rawPid, baseUrl, wire),
                )
            }
            return@mutate applyPinAndValidate(cur.copy(revision = cur.revision + 1L, providers = cur.providers + (rawPid to updated)))
        }
        val nextEndpoint = if (existing != null) {
            cur.activeEndpoint.update(
                newProviderId = existing.id, newBaseUrl = existing.baseUrl, newWire = existing.wire,
                newModel = params.model, newApiKey = existing.apiKey, newHeaders = existing.headers,
                newOfficialProvider = officialRegistry.isOfficial(existing.id, existing.baseUrl, existing.wire),
            )
        } else {
            val isOfficial = officialRegistry.isOfficial(rawPid, cur.activeEndpoint.canonicalEndpoint, cur.activeEndpoint.wire)
            cur.activeEndpoint.update(newProviderId = rawPid, newModel = params.model, newOfficialProvider = isOfficial)
        }
        val updatedProviders = existing?.let { cur.providers + (rawPid to it.copy(model = params.model)) } ?: cur.providers
        val keepPin = if (cur.cliPin != null && rawPid != cur.cliPin.unit.providerId) cur.cliPin else cur.cliPin
        applyPinAndValidate(cur.copy(revision = cur.revision + 1L, activeEndpoint = nextEndpoint, providers = updatedProviders, cliPin = keepPin))
    }

    suspend fun connect(params: ConfigConnectParams): ServerConfigSnapshot = mutate { cur ->
        val pid = asciiLowercase((params.providerId ?: "custom").trim())
        val baseUnit = cur.providers[pid]?.toUnit() ?: cur.activeEndpoint
        val targetWire = params.wire ?: baseUnit.wire
        val official = officialRegistry.isOfficial(pid, params.baseUrl, targetWire)
        val nextUnit = baseUnit.update(
            newProviderId = pid,
            newBaseUrl = params.baseUrl,
            newWire = targetWire,
            newModel = params.model ?: baseUnit.model,
            newApiKey = params.apiKey,
            clearApiKey = params.apiKey == null && CanonicalEndpoint.parse(params.baseUrl) != baseUnit.canonicalEndpoint,
            newHeaders = params.headers,
            newOfficialProvider = official,
        )
        val entry = ProviderProfileEntry(pid, nextUnit.baseUrl, nextUnit.wire, nextUnit.model, nextUnit.apiKey, nextUnit.headers, official)
        val nextProviders = deduplicateProvidersAsciiLastWins(cur.providers.entries.map { it.key to it.value } + (pid to entry))
        if (!params.setActive) {
            return@mutate applyPinAndValidate(cur.copy(revision = cur.revision + 1L, providers = nextProviders))
        }
        // Explicit active connect updates the active endpoint (and clears CLI pin only when setActive=true explicitly connects).
        val next = cur.copy(revision = cur.revision + 1L, activeEndpoint = nextUnit, providers = nextProviders, cliPin = null)
        applyPinAndValidate(next)
    }

    /** Reloads config from [filePort] without closing any `SessionStore`; preserves CLI pin, L1 ceiling, and extra sections. */
    suspend fun reload(): ServerConfigSnapshot = mutex.withLock {
        val bytes = filePort.readBytes()?.takeIf { it.isNotEmpty() } ?: return@withLock state.value
        val cur = state.value
        val parsed = decodeSnapshot(bytes.decodeToString(), cur)
        val candidate = applyPinAndValidate(parsed.copy(revision = cur.revision + 1L, cliPin = cur.cliPin))
        publishValidator(candidate)
        state.value = candidate
        candidate
    }

    private suspend fun mutate(transform: (ServerConfigSnapshot) -> ServerConfigSnapshot): ServerConfigSnapshot = mutex.withLock {
        val cur = state.value
        val previousBytes = filePort.readBytes()
        val preservedFromDisk = if (cur.preservedSections.isEmpty() && previousBytes != null && previousBytes.isNotEmpty()) {
            extractPreservedSections(previousBytes.decodeToString())
        } else {
            emptyMap()
        }
        val base = if (preservedFromDisk.isEmpty()) cur else cur.copy(preservedSections = preservedFromDisk)
        val candidate = transform(base)
        val serialized = encodeSnapshot(candidate).encodeToByteArray()
        filePort.writeAtomicBytes(serialized)
        try {
            publishValidator(candidate)
        } catch (t: Throwable) {
            if (previousBytes != null) runCatching { filePort.writeAtomicBytes(previousBytes) }
            throw t
        }
        state.value = candidate
        candidate
    }

    private fun applyPinAndValidate(snap: ServerConfigSnapshot): ServerConfigSnapshot {
        ceiling.validate(snap.approvalMode, snap.sandboxMode, snap.shellEnabled, snap.fileEditEnabled)
        val rawActive = snap.cliPin?.unit ?: snap.activeEndpoint
        val activeOfficial = officialRegistry.isOfficial(rawActive.providerId, rawActive.canonicalEndpoint, rawActive.wire)
        val effectiveEndpoint = rawActive.copy(officialProvider = activeOfficial)
        EndpointCredentialUnit.validateSecrets(effectiveEndpoint.apiKey, effectiveEndpoint.headers, effectiveEndpoint.officialProvider)
        val deduped = deduplicateProvidersAsciiLastWins(snap.providers.entries.map { it.key to it.value })
            .mapValues { (_, p) ->
                val pOfficial = officialRegistry.isOfficial(p.id, p.baseUrl, p.wire)
                EndpointCredentialUnit.validateSecrets(p.apiKey, p.headers, pOfficial)
                p.copy(officialProvider = pOfficial)
            }
        return snap.copy(activeEndpoint = effectiveEndpoint, providers = deduped)
    }

    private fun encodeSnapshot(snap: ServerConfigSnapshot): String = buildJsonObject {
        snap.preservedSections.forEach { (k, v) -> if (k !in OWNED_TOP_LEVEL_KEYS) put(k, v) }
        put("activeProviderId", snap.activeEndpoint.providerId)
        put("baseUrl", snap.activeEndpoint.baseUrl)
        put("wire", snap.activeEndpoint.wire)
        put("model", snap.activeEndpoint.model)
        snap.activeEndpoint.apiKey?.let { put("apiKey", it) }
        putJsonObject("headers") { snap.activeEndpoint.headers.forEach { (k, v) -> put(k, v) } }
        put("approvalMode", snap.approvalMode.name)
        put("sandboxMode", snap.sandboxMode.name)
        put("shellEnabled", snap.shellEnabled)
        put("fileEditEnabled", snap.fileEditEnabled)
        put("reasoningEffort", snap.reasoningEffort?.let(::JsonPrimitive) ?: JsonNull)
        putJsonObject("providers") {
            snap.providers.forEach { (id, p) ->
                putJsonObject(id) {
                    put("baseUrl", p.baseUrl); put("wire", p.wire); put("model", p.model)
                    p.apiKey?.let { put("apiKey", it) }
                    putJsonObject("headers") { p.headers.forEach { (k, v) -> put(k, v) } }
                }
            }
        }
    }.toString()

    private fun decodeProviders(obj: JsonObject, fallback: ServerConfigSnapshot): Map<String, ProviderProfileEntry> {
        val providerPairs = obj["providers"]?.jsonObject?.entries?.map { (k, v) ->
            val po = v.jsonObject
            val id = asciiLowercase(k.trim())
            val baseUrl = po.reqStr("baseUrl")
            val wire = po.str("wire") ?: fallback.activeEndpoint.wire
            val official = officialRegistry.isOfficial(id, baseUrl, wire)
            val hdrs = po["headers"]?.jsonObject?.entries?.associate { (hk, hv) -> hk to hv.jsonPrimitive.content }.orEmpty()
            k to ProviderProfileEntry(
                id = id,
                baseUrl = baseUrl,
                wire = wire,
                model = po.str("model") ?: fallback.activeEndpoint.model,
                apiKey = po.str("apiKey"),
                headers = EndpointCredentialUnit.sanitizeHeaders(hdrs),
                officialProvider = official,
            )
        }.orEmpty()
        return deduplicateProvidersAsciiLastWins(providerPairs)
    }

    private fun decodeSnapshot(raw: String, fallback: ServerConfigSnapshot): ServerConfigSnapshot {
        val obj = Json.parseToJsonElement(raw).jsonObject
        val preserved = obj.filterKeys { it !in OWNED_TOP_LEVEL_KEYS }
        val deduped = decodeProviders(obj, fallback)
        val activeId = asciiLowercase(obj.str("activeProviderId") ?: fallback.activeEndpoint.providerId)
        val activeFromProviders = deduped[activeId]
        val baseUrl = obj.str("baseUrl") ?: activeFromProviders?.baseUrl ?: fallback.activeEndpoint.baseUrl
        val wire = obj.str("wire") ?: activeFromProviders?.wire ?: fallback.activeEndpoint.wire
        val model = obj.str("model") ?: activeFromProviders?.model ?: fallback.activeEndpoint.model
        val targetCanonical = CanonicalEndpoint.parse(baseUrl)
        val sameEndpoint = activeFromProviders != null &&
            targetCanonical == CanonicalEndpoint.parse(activeFromProviders.baseUrl) &&
            asciiEqualsIgnoreCase(wire, activeFromProviders.wire)
        val explicitHeaders = obj["headers"]?.jsonObject?.entries?.associate { (hk, hv) -> hk to hv.jsonPrimitive.content }
        val official = officialRegistry.isOfficial(activeId, targetCanonical, wire)
        val apiKey = obj.str("apiKey") ?: if (sameEndpoint) activeFromProviders.apiKey else null
        val hdrs = EndpointCredentialUnit.sanitizeHeaders(explicitHeaders ?: if (sameEndpoint) activeFromProviders.headers else emptyMap())
        val unit = EndpointCredentialUnit(activeId, baseUrl, wire, model, apiKey, hdrs, official)
        return ServerConfigSnapshot(
            revision = fallback.revision,
            activeEndpoint = unit,
            providers = deduped,
            approvalMode = obj.str("approvalMode")?.let(ApprovalMode::valueOf) ?: fallback.approvalMode,
            sandboxMode = obj.str("sandboxMode")?.let(ProtocolSandboxMode::valueOf) ?: fallback.sandboxMode,
            shellEnabled = obj["shellEnabled"]?.jsonPrimitive?.booleanOrNull ?: fallback.shellEnabled,
            fileEditEnabled = obj["fileEditEnabled"]?.jsonPrimitive?.booleanOrNull ?: fallback.fileEditEnabled,
            reasoningEffort = if ("reasoningEffort" in obj) parseReasoningOption(obj["reasoningEffort"]!!) else fallback.reasoningEffort,
            preservedSections = preserved,
        )
    }

    private fun extractPreservedSections(raw: String): Map<String, JsonElement> = runCatching {
        Json.parseToJsonElement(raw).jsonObject.filterKeys { it !in OWNED_TOP_LEVEL_KEYS }
    }.getOrDefault(emptyMap())

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.reqStr(k: String): String = str(k) ?: throw IllegalArgumentException("Missing '$k' in config.")

    internal companion object {
        val OWNED_TOP_LEVEL_KEYS: Set<String> = setOf(
            "activeProviderId", "baseUrl", "wire", "model", "apiKey", "headers",
            "approvalMode", "sandboxMode", "shellEnabled", "fileEditEnabled", "reasoningEffort", "providers",
        )

        fun parseReasoningOption(value: JsonElement): String? = when (value) {
            is JsonNull -> null
            is JsonPrimitive -> normalizeReasoningEffort(value.contentOrNull)
            else -> throw IllegalArgumentException("Reasoning effort must be a string or null.")
        }

        fun normalizeReasoningEffort(raw: String?): String? {
            val norm = raw?.trim()?.lowercase().orEmpty()
            if (norm.isEmpty() || norm == "default" || norm == "auto") return null
            return when (norm) {
                "none", "off", "disabled", "false", "0" -> "none"
                "minimal", "low", "medium", "high", "xhigh", "max" -> norm
                else -> throw IllegalArgumentException(
                    "Unsupported reasoning effort '$raw'. Expected: default, none, minimal, low, medium, high, xhigh, max.",
                )
            }
        }

        fun buildOfficialRegistry(
            initial: ServerConfigSnapshot,
            officialProviderIds: Set<String>,
            explicit: Collection<OfficialEndpointSpec>,
        ): OfficialEndpointRegistry {
            val specs = ArrayList<OfficialEndpointSpec>(explicit.size + 4)
            specs += explicit
            val normalizedIds = officialProviderIds.map { asciiLowercase(it.trim()) }.toSet()
            val initActive = initial.activeEndpoint
            if (initActive.officialProvider || asciiLowercase(initActive.providerId) in normalizedIds) {
                specs += OfficialEndpointSpec(initActive.providerId, initActive.baseUrl, initActive.wire)
            }
            for ((_, p) in initial.providers) {
                if (p.officialProvider || asciiLowercase(p.id) in normalizedIds) {
                    specs += OfficialEndpointSpec(p.id, p.baseUrl, p.wire)
                }
            }
            return OfficialEndpointRegistry(specs)
        }
    }
}
