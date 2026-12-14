package cc.noharry.agent.appserver.protocol

/**
 * Pure-Kotlin parsed URI components (RFC 3986 subset) used for endpoint validation without `java.net.URI`.
 */
data class ParsedUri(
    val raw: String,
    val scheme: String?,
    val userInfo: String?,
    val host: String?,
    val port: Int?,
    val path: String,
    val query: String?,
    val fragment: String?,
)

/**
 * Parses [input] into URI components, returning null if blank, containing whitespace/control characters, or
 * carrying an invalid scheme, host, or port.
 */
fun parseUri(input: String): ParsedUri? {
    if (input.isEmpty() || input.any { it <= ' ' || it.code == ASCII_DEL }) return null

    val hashIndex = input.indexOf('#')
    val fragment = if (hashIndex >= 0) input.substring(hashIndex + 1) else null
    val beforeFragment = if (hashIndex >= 0) input.substring(0, hashIndex) else input

    val queryIndex = beforeFragment.indexOf('?')
    val query = if (queryIndex >= 0) beforeFragment.substring(queryIndex + 1) else null
    val beforeQuery = if (queryIndex >= 0) beforeFragment.substring(0, queryIndex) else beforeFragment

    val schemeEnd = findSchemeEnd(beforeQuery)
    val scheme = if (schemeEnd >= 0) beforeQuery.substring(0, schemeEnd).lowercase() else null
    val afterScheme = if (schemeEnd >= 0) beforeQuery.substring(schemeEnd + 1) else beforeQuery

    if (!afterScheme.startsWith("//")) {
        return ParsedUri(input, scheme, userInfo = null, host = null, port = null, path = afterScheme, query = query, fragment = fragment)
    }

    val authorityAndPath = afterScheme.substring(2)
    val pathStart = authorityAndPath.indexOf('/')
    val authority = if (pathStart >= 0) authorityAndPath.substring(0, pathStart) else authorityAndPath
    val path = if (pathStart >= 0) authorityAndPath.substring(pathStart) else ""
    val parsedAuthority = parseAuthority(authority) ?: return null

    return ParsedUri(
        raw = input,
        scheme = scheme,
        userInfo = parsedAuthority.userInfo,
        host = parsedAuthority.host,
        port = parsedAuthority.port,
        path = path,
        query = query,
        fragment = fragment,
    )
}

private data class ParsedAuthority(val userInfo: String?, val host: String?, val port: Int?)

private fun findSchemeEnd(value: String): Int {
    val colon = value.indexOf(':')
    if (colon <= 0) return -1
    val slash = value.indexOf('/')
    if (slash in 0 until colon) return -1
    if (!value[0].isAsciiLetter()) return -1
    for (i in 1 until colon) {
        val ch = value[i]
        if (!ch.isAsciiLetter() && ch !in '0'..'9' && ch != '+' && ch != '-' && ch != '.') return -1
    }
    return colon
}

private fun parseAuthority(authority: String): ParsedAuthority? {
    if (authority.isEmpty()) return ParsedAuthority(userInfo = null, host = null, port = null)
    val atIndex = authority.indexOf('@')
    val userInfo = if (atIndex >= 0) authority.substring(0, atIndex) else null
    val hostPort = if (atIndex >= 0) authority.substring(atIndex + 1) else authority
    if ('@' in hostPort) return null
    if (hostPort.isEmpty()) return ParsedAuthority(userInfo = userInfo, host = null, port = null)

    return if (hostPort.startsWith('[')) {
        parseIpv6HostPort(userInfo, hostPort)
    } else {
        parseRegNameHostPort(userInfo, hostPort)
    }
}

private fun parseIpv6HostPort(userInfo: String?, hostPort: String): ParsedAuthority? {
    val closeBracket = hostPort.indexOf(']')
    if (closeBracket <= 1) return null
    val inside = hostPort.substring(1, closeBracket)
    if (!inside.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
    val host = hostPort.substring(0, closeBracket + 1)
    val rest = hostPort.substring(closeBracket + 1)
    val port = parseOptionalPort(rest) ?: return null
    return ParsedAuthority(userInfo, host, port.value)
}

private fun parseRegNameHostPort(userInfo: String?, hostPort: String): ParsedAuthority? {
    val colon = hostPort.indexOf(':')
    val host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
    val rest = if (colon >= 0) hostPort.substring(colon) else ""
    if (host.isEmpty() || !host.all(::isHostChar)) return null
    val port = parseOptionalPort(rest) ?: return null
    return ParsedAuthority(userInfo, host, port.value)
}

private class OptionalPort(val value: Int?)

private fun parseOptionalPort(rest: String): OptionalPort? {
    if (rest.isEmpty()) return OptionalPort(null)
    if (!rest.startsWith(':')) return null
    val digits = rest.substring(1)
    if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
    val parsed = digits.toIntOrNull() ?: return null
    if (parsed !in 0..MAX_PORT) return null
    return OptionalPort(parsed)
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun isHostChar(ch: Char): Boolean =
    ch.isAsciiLetter() || ch in '0'..'9' || ch == '.' || ch == '-' || ch == '_' || ch == '~' || ch == '%'

private const val ASCII_DEL = 0x7F
private const val MAX_PORT = 65_535
