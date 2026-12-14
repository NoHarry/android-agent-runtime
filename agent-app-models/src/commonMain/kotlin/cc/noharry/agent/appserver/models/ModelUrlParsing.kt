package cc.noharry.agent.appserver.models

/** Parsed components of an HTTP(S) URL without `java.net.URI`, safe on JVM, Android, and iOS. */
internal data class ParsedModelUrl(
    val scheme: String,
    val host: String,
    val port: Int?,
    val hasUserInfo: Boolean,
    val path: String,
)

/** Parses a standard hierarchical URL into scheme, lowercase host, optional port, user-info flag, and path. */
internal fun parseModelUrl(raw: String): ParsedModelUrl? {
    val text = raw.trim()
    if (text.isEmpty() || text.any { it <= ' ' }) return null
    val schemeEnd = text.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = text.substring(0, schemeEnd)
    if (!isValidScheme(scheme)) return null
    val afterScheme = text.substring(schemeEnd + 3)
    val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
    val authority = afterScheme.substring(0, authorityEnd)
    if (authority.isEmpty()) return null
    val remainder = afterScheme.substring(authorityEnd)
    val pathEnd = remainder.indexOfAny(charArrayOf('?', '#')).let { if (it < 0) remainder.length else it }
    val path = remainder.substring(0, pathEnd)
    return parseAuthority(scheme.lowercase(), authority, path)
}

private fun parseAuthority(scheme: String, authority: String, path: String): ParsedModelUrl? {
    val atIndex = authority.lastIndexOf('@')
    val hasUserInfo = atIndex >= 0
    val hostPort = if (hasUserInfo) authority.substring(atIndex + 1) else authority
    if (hostPort.isEmpty()) return null
    val parsedHostPort = if (hostPort.startsWith('[')) parseBracketedHost(hostPort) else parsePlainHost(hostPort)
    val (host, port) = parsedHostPort ?: return null
    if (host.isEmpty() || host.any { it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }) return null
    return ParsedModelUrl(scheme, host.lowercase(), port, hasUserInfo, path)
}

private fun parseBracketedHost(hostPort: String): Pair<String, Int?>? {
    val close = hostPort.indexOf(']')
    if (close <= 1) return null
    val host = hostPort.substring(0, close + 1)
    val tail = hostPort.substring(close + 1)
    if (tail.isEmpty()) return host to null
    if (!tail.startsWith(':')) return null
    val port = parsePort(tail.substring(1)) ?: return null
    return host to port
}

private fun parsePlainHost(hostPort: String): Pair<String, Int?>? {
    val colon = hostPort.lastIndexOf(':')
    if (colon < 0) return hostPort to null
    if (hostPort.indexOf(':') != colon) return null
    val host = hostPort.substring(0, colon)
    val port = parsePort(hostPort.substring(colon + 1)) ?: return null
    return host to port
}

private fun parsePort(text: String): Int? =
    text.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it in MIN_PORT..MAX_PORT }

private fun isValidScheme(scheme: String): Boolean =
    scheme[0].isLetter() && scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }

/** The host of a URL in lowercase, or null when the URL cannot be parsed. */
internal fun String.modelUrlHost(): String? = parseModelUrl(this)?.host

/** The model id without a relay/vendor prefix (`relay/model` becomes `model`). */
internal fun String.bareModelId(): String = substringAfterLast('/')

private const val MIN_PORT = 1
private const val MAX_PORT = 65_535
