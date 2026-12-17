package cc.noharry.agent.appserver.config

/**
 * Canonical normalized HTTP(S) endpoint identity (`BC-6`):
 * - ASCII-lowercased `scheme` (`http` or `https`) and `host`
 * - Default ports (`http:80`, `https:443`) omitted; explicit non-default ports preserved
 * - Case-sensitive `path` preserved exactly (trailing slashes trimmed unless root)
 * - Embedded userinfo, queries, fragments, and control/whitespace characters rejected
 */
internal data class CanonicalEndpoint(
    val scheme: String,
    val host: String,
    val port: Int?,
    val path: String,
) {
    val canonicalUrl: String = buildString {
        append(scheme).append("://").append(host)
        if (port != null) append(':').append(port)
        append(path)
    }

    override fun toString(): String = canonicalUrl

    companion object {
        fun parse(rawUrl: String): CanonicalEndpoint {
            val trimmed = rawUrl.trim()
            require(trimmed.isNotEmpty()) { "Endpoint URL must not be blank." }
            require(trimmed.none { it <= ' ' || it == '?' || it == '#' }) {
                "Endpoint URL must not contain whitespace, control characters, query, or fragment."
            }
            val schemeEnd = trimmed.indexOf("://")
            require(schemeEnd > 0) { "Endpoint URL must include an explicit http:// or https:// scheme." }
            val scheme = asciiLowercase(trimmed.substring(0, schemeEnd))
            require(scheme == "http" || scheme == "https") { "Unsupported endpoint scheme '$scheme'." }
            val rest = trimmed.substring(schemeEnd + 3)
            val pathStart = rest.indexOf('/')
            val authority = if (pathStart < 0) rest else rest.substring(0, pathStart)
            require(authority.isNotEmpty() && '@' !in authority) {
                "Endpoint URL must have a non-empty host without embedded credentials."
            }
            val (host, port) = parseAuthority(authority, scheme)
            val rawPath = if (pathStart < 0) "" else rest.substring(pathStart)
            val normalizedPath = normalizePath(rawPath)
            return CanonicalEndpoint(scheme, host, port, normalizedPath)
        }

        private fun parseAuthority(authority: String, scheme: String): Pair<String, Int?> {
            val (rawHost, portStr) = if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                require(close > 1) { "Invalid IPv6 host in endpoint URL." }
                val after = authority.substring(close + 1)
                val p = when {
                    after.isEmpty() -> null
                    after.startsWith(":") -> after.substring(1)
                    else -> throw IllegalArgumentException("Unexpected characters after IPv6 host.")
                }
                authority.substring(0, close + 1) to p
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon < 0) authority to null
                else authority.substring(0, colon) to authority.substring(colon + 1)
            }
            require(rawHost.isNotBlank()) { "Endpoint host must not be blank." }
            val host = asciiLowercase(rawHost)
            val parsedPort = portStr?.let { s ->
                val p = s.toIntOrNull() ?: throw IllegalArgumentException("Invalid port '$s'.")
                require(p in 1..65535) { "Port out of range: $p" }
                p
            }
            val effectivePort = when {
                scheme == "http" && parsedPort == 80 -> null
                scheme == "https" && parsedPort == 443 -> null
                else -> parsedPort
            }
            return host to effectivePort
        }

        private fun normalizePath(rawPath: String): String {
            if (rawPath.isEmpty() || rawPath == "/") return ""
            var end = rawPath.length
            while (end > 1 && rawPath[end - 1] == '/') end--
            return rawPath.substring(0, end)
        }
    }
}

/**
 * Atomic `(baseUrl, apiKey, headers)` endpoint credential unit (`BC-6`).
 *
 * Switching canonical endpoint or wire protocol unconditionally scrubs prior `apiKey` and `headers`,
 * and custom (non-official) endpoints forbid `{env:...}` interpolation.
 */
internal data class EndpointCredentialUnit(
    val providerId: String,
    val baseUrl: String,
    val wire: String,
    val model: String,
    val apiKey: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val officialProvider: Boolean = false,
) {
    val canonicalEndpoint: CanonicalEndpoint = CanonicalEndpoint.parse(baseUrl)

    init {
        require(wire.isNotBlank()) { "Wire protocol must not be blank." }
        validateSecrets(apiKey, headers, officialProvider)
    }

    /**
     * Produces a new unit when endpoint, protocol, model, or credentials change.
     * Any canonical endpoint or wire change scrubs all prior credentials unconditionally.
     */
    fun update(
        newProviderId: String? = null,
        newBaseUrl: String? = null,
        newWire: String? = null,
        newModel: String? = null,
        newApiKey: String? = null,
        clearApiKey: Boolean = false,
        newHeaders: Map<String, String>? = null,
        newOfficialProvider: Boolean? = null,
    ): EndpointCredentialUnit {
        val targetBaseUrl = newBaseUrl ?: baseUrl
        val targetWire = newWire ?: wire
        val targetCanonical = CanonicalEndpoint.parse(targetBaseUrl)
        val endpointOrWireChanged =
            targetCanonical != canonicalEndpoint || !asciiEqualsIgnoreCase(targetWire, wire)
        val targetOfficial = newOfficialProvider ?: if (endpointOrWireChanged) false else officialProvider

        val effectiveKey = when {
            clearApiKey -> null
            endpointOrWireChanged -> newApiKey?.takeIf { it.isNotBlank() }
            newApiKey != null -> newApiKey.takeIf { it.isNotBlank() }
            else -> apiKey
        }
        val effectiveHeaders = when {
            endpointOrWireChanged -> sanitizeHeaders(newHeaders.orEmpty())
            newHeaders != null -> sanitizeHeaders(newHeaders)
            else -> headers
        }
        return EndpointCredentialUnit(
            providerId = newProviderId ?: providerId,
            baseUrl = targetBaseUrl,
            wire = targetWire,
            model = newModel ?: model,
            apiKey = effectiveKey,
            headers = effectiveHeaders,
            officialProvider = targetOfficial,
        )
    }

    companion object {
        private val ENV_PLACEHOLDER = Regex("""\{env:[^}]+\}""")

        fun containsEnvPlaceholder(value: String): Boolean = ENV_PLACEHOLDER.containsMatchIn(value)

        fun validateSecrets(apiKey: String?, headers: Map<String, String>, officialProvider: Boolean) {
            if (officialProvider) return
            if (apiKey != null && containsEnvPlaceholder(apiKey)) {
                throw IllegalArgumentException("Custom endpoints must not use {env:...} secret interpolation.")
            }
            for ((k, v) in headers) {
                if (containsEnvPlaceholder(v)) {
                    throw IllegalArgumentException("Custom endpoint header '$k' must not use {env:...} interpolation.")
                }
            }
        }

        fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap<String, String>(raw.size)
            for ((k, v) in raw) {
                val key = k.trim()
                require(key.isNotEmpty()) { "Header name must not be blank." }
                require('\r' !in key && '\n' !in key && '\r' !in v && '\n' !in v) {
                    "Header name/value must not contain CR/LF."
                }
                out[key] = v
            }
            return out
        }
    }
}

/** Pure ASCII-only lowercase avoiding Unicode locale case-folding collisions (`BC-6`). */
internal fun asciiLowercase(value: String): String {
    val chars = CharArray(value.length)
    for (i in value.indices) {
        val c = value[i]
        chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
    }
    return chars.concatToString()
}

internal fun asciiEqualsIgnoreCase(a: String, b: String): Boolean =
    a.length == b.length && asciiLowercase(a) == asciiLowercase(b)

/** Deduplicates provider entries by pure ASCII lowercase key with deterministic last-wins precedence (`BC-6`). */
internal fun <T> deduplicateProvidersAsciiLastWins(entries: List<Pair<String, T>>): Map<String, T> {
    val out = LinkedHashMap<String, T>()
    for ((rawKey, value) in entries) {
        val key = asciiLowercase(rawKey.trim())
        require(key.isNotEmpty()) { "Provider key must not be blank." }
        if (key in out) out.remove(key)
        out[key] = value
    }
    return out
}

/**
 * Host-controlled authoritative official endpoint specification (`BC-6`).
 * Only an exact `(providerId, canonicalBaseUrl, wire)` match permits `{env:...}` interpolation.
 */
internal data class OfficialEndpointSpec(
    val providerId: String,
    val baseUrl: String,
    val wire: String,
) {
    val normalizedProviderId: String = asciiLowercase(providerId.trim())
    val canonicalEndpoint: CanonicalEndpoint = CanonicalEndpoint.parse(baseUrl)
    val normalizedWire: String = asciiLowercase(wire.trim())

    init {
        require(normalizedProviderId.isNotEmpty()) { "Official providerId must not be blank." }
        require(normalizedWire.isNotEmpty()) { "Official wire must not be blank." }
    }

    fun matches(providerId: String, endpoint: CanonicalEndpoint, wire: String): Boolean =
        normalizedProviderId == asciiLowercase(providerId.trim()) &&
            canonicalEndpoint == endpoint &&
            normalizedWire == asciiLowercase(wire.trim())
}

/** Host-controlled immutable registry mapping official providers to exact canonical `(baseUrl, wire)` pairs (`BC-6`). */
internal class OfficialEndpointRegistry(entries: Collection<OfficialEndpointSpec> = emptyList()) {
    private val byProvider: Map<String, List<OfficialEndpointSpec>> = entries.groupBy { it.normalizedProviderId }

    fun isOfficial(providerId: String, baseUrl: String, wire: String): Boolean {
        val parsed = runCatching { CanonicalEndpoint.parse(baseUrl) }.getOrNull() ?: return false
        return isOfficial(providerId, parsed, wire)
    }

    fun isOfficial(providerId: String, endpoint: CanonicalEndpoint, wire: String): Boolean =
        byProvider[asciiLowercase(providerId.trim())]?.any { it.matches(providerId, endpoint, wire) } == true

    companion object {
        val EMPTY: OfficialEndpointRegistry = OfficialEndpointRegistry(emptyList())
    }
}
