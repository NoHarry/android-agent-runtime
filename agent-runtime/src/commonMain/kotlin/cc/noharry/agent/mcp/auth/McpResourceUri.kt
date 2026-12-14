package cc.noharry.agent.mcp.auth

/** Parsed components of a validated HTTP(S) URI without fragment. */
data class ParsedHttpUri(
    val scheme: String,
    val host: String,
    val port: Int?,
    val path: String,
    val query: String?,
) {
    /** Canonical `scheme://host[:port]` origin with default port omitted. */
    val origin: String
        get() = if (port == null) "$scheme://$host" else "$scheme://$host:$port"

    /** Canonical RFC 8707 URI string: lowercase scheme/host, no default port, no fragment, exact path. */
    val canonical: String
        get() = buildString {
            append(origin)
            append(path)
            if (query != null) {
                append('?')
                append(query)
            }
        }
}

/**
 * RFC 8707 resource indicator canonicalization and HTTPS/loopback transport security enforcement
 * implemented in pure KMP Kotlin (zero `java.*` imports).
 */
object McpResourceUri {
    /**
     * Canonicalizes an HTTP(S) resource URI per RFC 8707 & MCP OAuth 2.1:
     * - Lowercases scheme and host
     * - Strips default ports (`:443` for `https`, `:80` for `http`)
     * - Strips fragment (`#...`)
     * - Preserves exact path and query (never silently strips path segments)
     * - Rejects non-HTTP(S) schemes, userinfo (`@`), and malformed hosts/ports
     */
    fun canonicalize(url: String): String = parse(url).canonical

    /** Parses and validates an HTTP(S) URI into normalized [ParsedHttpUri] components. */
    fun parse(url: String): ParsedHttpUri {
        val trimmed = url.trim()
        require(trimmed.isNotEmpty()) { "Resource URL must not be blank." }
        val schemeSep = trimmed.indexOf("://")
        require(schemeSep > 0) { "Resource URL must include an HTTP(S) scheme." }
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        require(scheme == SCHEME_HTTPS || scheme == SCHEME_HTTP) {
            "Unsupported URI scheme '$scheme'; only http and https are allowed."
        }
        val withoutFragment = stripFragment(trimmed.substring(schemeSep + SCHEME_SEP_LEN))
        val (authority, path, query) = splitAuthorityPathQuery(withoutFragment)
        val (host, rawPort) = parseAuthority(authority)
        val normalizedPort = normalizePort(scheme, rawPort)
        return ParsedHttpUri(
            scheme = scheme,
            host = host,
            port = normalizedPort,
            path = path,
            query = query,
        )
    }

    /** True when [host] is an allowed local loopback address (`localhost`, `127.0.0.1`, `[::1]`). */
    fun isLoopbackHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        return lower == "localhost" || lower == "127.0.0.1" || lower == "[::1]"
    }

    /** True when [url] uses HTTPS, or HTTP exclusively on a loopback host for local development/testing. */
    fun isSecureUrl(url: String): Boolean {
        val parsed = try {
            parse(url)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return parsed.scheme == SCHEME_HTTPS || isLoopbackHost(parsed.host)
    }

    /**
     * Enforces HTTPS for remote endpoints while allowing `http://localhost`, `http://127.0.0.1`,
     * and `http://[::1]` for local development/testing. Returns the canonicalized URI.
     */
    fun requireSecureUrl(url: String, label: String = "OAuth endpoint"): String {
        val parsed = parse(url)
        require(parsed.scheme == SCHEME_HTTPS || isLoopbackHost(parsed.host)) {
            "$label must use HTTPS for non-loopback host '${parsed.host}'."
        }
        return parsed.canonical
    }

    /**
     * Enforces strict HTTPS (used for Client ID Metadata Document URLs per OAuth CIMD draft).
     */
    fun requireHttpsUrl(url: String, label: String = "Client metadata document URL"): String {
        val parsed = parse(url)
        require(parsed.scheme == SCHEME_HTTPS) { "$label must use the https scheme." }
        require(parsed.path.isNotEmpty() && parsed.path != "/") {
            "$label must contain a non-root path component."
        }
        return parsed.canonical
    }
}

private fun stripFragment(remainder: String): String {
    val hash = remainder.indexOf('#')
    return if (hash < 0) remainder else remainder.substring(0, hash)
}

private fun splitAuthorityPathQuery(remainder: String): Triple<String, String, String?> {
    val slash = remainder.indexOf('/')
    val question = remainder.indexOf('?')
    val authorityEnd = when {
        slash >= 0 && question >= 0 -> minOf(slash, question)
        slash >= 0 -> slash
        question >= 0 -> question
        else -> remainder.length
    }
    val authority = remainder.substring(0, authorityEnd)
    val tail = remainder.substring(authorityEnd)
    val qIndex = tail.indexOf('?')
    val path = if (qIndex < 0) tail else tail.substring(0, qIndex)
    val query = if (qIndex < 0) null else tail.substring(qIndex + 1)
    return Triple(authority, path, query)
}

private fun parseAuthority(authority: String): Pair<String, Int?> {
    require(authority.isNotEmpty()) { "URI authority (host) must not be empty." }
    require('@' !in authority) { "URI authority must not contain userinfo ('@')." }
    require(authority.none { it.isWhitespace() || it.code < MIN_VISIBLE_ASCII }) {
        "URI authority contains invalid whitespace or control characters."
    }
    return if (authority.startsWith('[')) {
        parseIpv6Authority(authority)
    } else {
        parseHostPortAuthority(authority)
    }
}

private fun parseIpv6Authority(authority: String): Pair<String, Int?> {
    val closeBracket = authority.indexOf(']')
    require(closeBracket > 1) { "Malformed IPv6 host literal in URI authority." }
    val host = authority.substring(0, closeBracket + 1).lowercase()
    val suffix = authority.substring(closeBracket + 1)
    if (suffix.isEmpty()) return host to null
    require(suffix.startsWith(':')) { "Unexpected characters after IPv6 literal in URI authority." }
    return host to parsePort(suffix.substring(1))
}

private fun parseHostPortAuthority(authority: String): Pair<String, Int?> {
    val colon = authority.indexOf(':')
    if (colon < 0) {
        return authority.lowercase() to null
    }
    require(authority.indexOf(':', colon + 1) < 0) { "Malformed host/port in URI authority." }
    val host = authority.substring(0, colon).lowercase()
    require(host.isNotEmpty()) { "URI host must not be empty." }
    return host to parsePort(authority.substring(colon + 1))
}

private fun parsePort(portText: String): Int {
    require(portText.isNotEmpty() && portText.all(Char::isDigit)) { "Invalid URI port '$portText'." }
    val port = portText.toIntOrNull() ?: throw IllegalArgumentException("Invalid URI port '$portText'.")
    require(port in MIN_PORT..MAX_PORT) { "URI port out of range: $port." }
    return port
}

private fun normalizePort(scheme: String, port: Int?): Int? = when {
    port == null -> null
    scheme == SCHEME_HTTPS && port == DEFAULT_HTTPS_PORT -> null
    scheme == SCHEME_HTTP && port == DEFAULT_HTTP_PORT -> null
    else -> port
}

internal fun appendQueryParameters(baseUrl: String, params: List<Pair<String, String>>): String {
    if (params.isEmpty()) return baseUrl
    val hash = baseUrl.indexOf('#')
    val beforeHash = if (hash < 0) baseUrl else baseUrl.substring(0, hash)
    val encoded = params.joinToString("&") { (k, v) -> "${percentEncode(k)}=${percentEncode(v)}" }
    val sep = when {
        '?' !in beforeHash -> "?"
        beforeHash.endsWith('?') || beforeHash.endsWith('&') -> ""
        else -> "&"
    }
    return "$beforeHash$sep$encoded"
}

internal fun encodeFormBody(params: List<Pair<String, String>>): String =
    params.joinToString("&") { (k, v) -> "${percentEncode(k)}=${percentEncode(v)}" }

internal fun parseQueryParameters(urlOrQuery: String): Map<String, String> {
    val withoutFragment = stripFragment(urlOrQuery)
    val qIndex = withoutFragment.indexOf('?')
    val query = if (qIndex >= 0) withoutFragment.substring(qIndex + 1) else withoutFragment
    if (query.isEmpty()) return emptyMap()
    val result = linkedMapOf<String, String>()
    query.split('&').forEach { part ->
        if (part.isEmpty()) return@forEach
        val eq = part.indexOf('=')
        val rawKey = if (eq < 0) part else part.substring(0, eq)
        val rawValue = if (eq < 0) "" else part.substring(eq + 1)
        val key = percentDecode(rawKey)
        if (key.isNotEmpty() && key !in result) {
            result[key] = percentDecode(rawValue)
        }
    }
    return result
}

internal fun percentEncode(value: String): String {
    val bytes = value.encodeToByteArray()
    val out = StringBuilder(bytes.size)
    for (byte in bytes) {
        val code = byte.toInt() and BYTE_MASK
        if (isUnreservedUriByte(code)) {
            out.append(code.toChar())
        } else {
            out.append('%')
            out.append(HEX_CHARS[code ushr 4])
            out.append(HEX_CHARS[code and LOW_NIBBLE])
        }
    }
    return out.toString()
}

internal fun percentDecode(value: String): String {
    if ('%' !in value && '+' !in value) return value
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        when {
            ch == '+' -> {
                bytes += ' '.code.toByte()
                i++
            }
            ch == '%' && i + 2 < value.length -> {
                val hi = decodeHexDigit(value[i + 1])
                val lo = decodeHexDigit(value[i + 2])
                if (hi >= 0 && lo >= 0) {
                    bytes += ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    bytes += ch.code.toByte()
                    i++
                }
            }
            else -> {
                ch.toString().encodeToByteArray().forEach { bytes += it }
                i++
            }
        }
    }
    return bytes.toByteArray().decodeToString()
}

private fun isUnreservedUriByte(code: Int): Boolean =
    (code in 'a'.code..'z'.code) ||
        (code in 'A'.code..'Z'.code) ||
        (code in '0'.code..'9'.code) ||
        code == '-'.code || code == '.'.code || code == '_'.code || code == '~'.code

private fun decodeHexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private const val SCHEME_HTTPS = "https"
private const val SCHEME_HTTP = "http"
private const val SCHEME_SEP_LEN = 3
private const val DEFAULT_HTTPS_PORT = 443
private const val DEFAULT_HTTP_PORT = 80
private const val MIN_PORT = 1
private const val MAX_PORT = 65535
private const val MIN_VISIBLE_ASCII = 0x21
private const val BYTE_MASK = 0xFF
private const val LOW_NIBBLE = 0x0F
private const val HEX_CHARS = "0123456789ABCDEF"
