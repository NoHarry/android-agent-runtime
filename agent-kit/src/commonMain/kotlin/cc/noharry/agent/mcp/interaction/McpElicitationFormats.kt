package cc.noharry.agent.mcp.interaction

import kotlinx.serialization.json.JsonPrimitive

internal data class ParsedJsonNumber(
    val doubleValue: Double,
    val exactLong: Long?,
    val isFinite: Boolean,
    val isExactInteger: Boolean,
)

internal fun parseJsonNumber(primitive: JsonPrimitive): ParsedJsonNumber? {
    if (primitive.isString) return null
    val raw = primitive.content
    if (raw == "true" || raw == "false" || raw == "null") return null
    if (raw == "NaN" || raw == "Infinity" || raw == "-Infinity" || raw == "+Infinity") {
        return ParsedJsonNumber(Double.NaN, null, isFinite = false, isExactInteger = false)
    }
    if (!JSON_NUMBER_REGEX.matches(raw)) return null
    val doubleValue = raw.toDoubleOrNull() ?: return ParsedJsonNumber(Double.NaN, null, isFinite = false, isExactInteger = false)
    if (!doubleValue.isFinite()) {
        return ParsedJsonNumber(doubleValue, null, isFinite = false, isExactInteger = false)
    }
    val exactLong = raw.toLongOrNull()
    val exactInt = exactLong != null || hasZeroFractionalPart(raw)
    return ParsedJsonNumber(doubleValue, exactLong, isFinite = true, isExactInteger = exactInt)
}

internal fun compareNumberToBound(value: ParsedJsonNumber, bound: ParsedJsonNumber): Int {
    if (value.exactLong != null && bound.exactLong != null) {
        return value.exactLong.compareTo(bound.exactLong)
    }
    return value.doubleValue.compareTo(bound.doubleValue)
}

internal fun unicodeCodePointCount(value: String): Int {
    var count = 0
    var i = 0
    while (i < value.length) {
        if (value[i].isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()) {
            i += 2
        } else {
            i++
        }
        count++
    }
    return count
}

internal fun isValidStringFormat(format: String, value: String): Boolean = when (format) {
    "email" -> isValidEmail(value)
    "uri" -> isValidUri(value)
    "date" -> isValidIsoDate(value)
    "date-time" -> isValidIsoDateTime(value)
    else -> true
}

internal fun isValidEmail(value: String): Boolean {
    if (value.isEmpty() || value.length > MAX_EMAIL_LENGTH) return false
    val at = value.indexOf('@')
    if (at <= 0 || at != value.lastIndexOf('@')) return false
    val local = value.substring(0, at)
    val domain = value.substring(at + 1)
    return isValidEmailLocal(local) && isValidEmailDomain(domain)
}

internal fun isValidUri(value: String): Boolean {
    if (value.isEmpty() || !hasOnlyValidUriChars(value) || !hasValidPercentEncoding(value)) return false
    val colon = value.indexOf(':')
    if (colon <= 0) return false
    val scheme = value.substring(0, colon)
    if (!URI_SCHEME_REGEX.matches(scheme)) return false
    val rest = value.substring(colon + 1)
    if (rest.isEmpty()) return false
    if (!rest.startsWith("//")) return true
    return isValidUriAuthorityTail(scheme.lowercase(), rest.substring(2))
}

internal fun isValidIsoDate(value: String): Boolean {
    if (value.length != 10 || value[4] != '-' || value[7] != '-') return false
    val year = parseAsciiDigits(value, 0, 4) ?: return false
    val month = parseAsciiDigits(value, 5, 7) ?: return false
    val day = parseAsciiDigits(value, 8, 10) ?: return false
    if (month !in 1..12) return false
    return day in 1..daysInMonth(year, month)
}

internal fun isValidIsoDateTime(value: String): Boolean {
    if (value.length < 20) return false
    if (!isValidIsoDate(value.substring(0, 10))) return false
    val sep = value[10]
    if (sep != 'T' && sep != 't') return false
    if (value[13] != ':' || value[16] != ':') return false
    val hour = parseAsciiDigits(value, 11, 13) ?: return false
    val minute = parseAsciiDigits(value, 14, 16) ?: return false
    val second = parseAsciiDigits(value, 17, 19) ?: return false
    if (hour !in 0..23 || minute !in 0..59) return false
    val validSecond = second in 0..59 || (second == 60 && hour == 23 && minute == 59)
    if (!validSecond) return false
    var idx = 19
    if (idx < value.length && value[idx] == '.') {
        idx++
        val fracStart = idx
        while (idx < value.length && value[idx] in '0'..'9') idx++
        if (idx == fracStart) return false
    }
    return isValidTimezoneSuffix(value, idx)
}

internal fun hasValidPercentEncoding(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        if (value[i] == '%') {
            if (i + 2 >= value.length || !isHexDigit(value[i + 1]) || !isHexDigit(value[i + 2])) return false
            i += 3
        } else {
            i++
        }
    }
    return true
}

internal fun isValidDnsHostname(host: String): Boolean {
    if (host.isEmpty() || host.length > MAX_HOSTNAME_LENGTH) return false
    if (host.startsWith('.') || host.endsWith('.')) return false
    val labels = host.split('.')
    return labels.all(::isValidDnsLabel)
}

internal fun isValidIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        if (part.isEmpty() || part.length > 3) return@all false
        if (part.length > 1 && part[0] == '0') return@all false
        val num = parseAsciiDigits(part, 0, part.length) ?: return@all false
        num in 0..255
    }
}

internal fun isValidBracketedIpv6(host: String): Boolean {
    if (host.length < 4 || !host.startsWith('[') || !host.endsWith(']')) return false
    val inner = host.substring(1, host.length - 1)
    if (':' !in inner) return false
    return inner.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
}

private fun isValidEmailLocal(local: String): Boolean {
    if (local.isEmpty() || local.length > 64) return false
    if (local.startsWith('.') || local.endsWith('.') || ".." in local) return false
    return local.all { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in EMAIL_LOCAL_SPECIALS
    }
}

private fun isValidEmailDomain(domain: String): Boolean {
    if (domain.isEmpty() || domain.length > MAX_HOSTNAME_LENGTH || '.' !in domain) return false
    val labels = domain.split('.')
    if (labels.size < 2 || !labels.all(::isValidDnsLabel)) return false
    val tld = labels.last()
    return (tld.length >= 2 && tld.all { it in 'a'..'z' || it in 'A'..'Z' }) ||
        (tld.startsWith("xn--", ignoreCase = true) && tld.length >= 6)
}

private fun isValidDnsLabel(label: String): Boolean {
    if (label.isEmpty() || label.length > 63) return false
    if (label.startsWith('-') || label.endsWith('-')) return false
    return label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
}

private fun hasOnlyValidUriChars(value: String): Boolean {
    for (ch in value) {
        if (ch.code !in 0x21..0x7E) return false
        if (ch in DISALLOWED_URI_CHARS) return false
    }
    return true
}

private fun isValidUriAuthorityTail(scheme: String, tail: String): Boolean {
    val endOfAuth = tail.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) tail.length else it }
    val authority = tail.substring(0, endOfAuth)
    if (authority.isEmpty()) {
        if (scheme == "http" || scheme == "https") return false
        return endOfAuth < tail.length && tail[endOfAuth] == '/'
    }
    val hostPort = authority.substringAfter('@')
    if (hostPort.isEmpty()) return false
    if (hostPort.startsWith('[')) {
        val close = hostPort.indexOf(']')
        if (close < 0) return false
        if (!isValidBracketedIpv6(hostPort.substring(0, close + 1))) return false
        val portTail = hostPort.substring(close + 1)
        return portTail.isEmpty() || (portTail.startsWith(':') && isValidPortDigits(portTail.substring(1)))
    }
    val colon = hostPort.indexOf(':')
    if (colon < 0) return true
    if (hostPort.indexOf(':', colon + 1) >= 0) return false
    return colon > 0 && isValidPortDigits(hostPort.substring(colon + 1))
}

private fun isValidPortDigits(port: String): Boolean {
    if (port.isEmpty() || port.length > 5) return false
    val num = parseAsciiDigits(port, 0, port.length) ?: return false
    return num in 1..65535
}

private fun isValidTimezoneSuffix(value: String, start: Int): Boolean {
    if (start >= value.length) return false
    val sign = value[start]
    if (sign == 'Z' || sign == 'z') return start == value.length - 1
    if (sign != '+' && sign != '-') return false
    if (value.length - start != 6 || value[start + 3] != ':') return false
    val tzHour = parseAsciiDigits(value, start + 1, start + 3) ?: return false
    val tzMinute = parseAsciiDigits(value, start + 4, start + 6) ?: return false
    return tzHour in 0..23 && tzMinute in 0..59
}

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    1, 3, 5, 7, 8, 10, 12 -> 31
    4, 6, 9, 11 -> 30
    2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
    else -> 0
}

private fun parseAsciiDigits(input: String, start: Int, end: Int): Int? {
    var result = 0
    for (i in start until end) {
        val ch = input[i]
        if (ch !in '0'..'9') return null
        result = result * 10 + (ch - '0')
    }
    return result
}

private fun hasZeroFractionalPart(raw: String): Boolean {
    val expIndex = raw.indexOfAny(charArrayOf('e', 'E'))
    val mantissa = if (expIndex < 0) raw else raw.substring(0, expIndex)
    val exponent = if (expIndex < 0) 0 else raw.substring(expIndex + 1).toIntOrNull() ?: return false
    val unsigned = if (mantissa.startsWith('-')) mantissa.substring(1) else mantissa
    val dot = unsigned.indexOf('.')
    val intPart = if (dot < 0) unsigned else unsigned.substring(0, dot)
    val fracPart = if (dot < 0) "" else unsigned.substring(dot + 1)
    val digits = (intPart + fracPart).trimEnd('0')
    if (digits.isEmpty() || digits.all { it == '0' }) return true
    val decimalPointAfter = intPart.length + exponent
    return digits.length <= decimalPointAfter
}

private fun isHexDigit(ch: Char): Boolean =
    ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

private const val MAX_EMAIL_LENGTH = 254
private const val MAX_HOSTNAME_LENGTH = 253
private const val EMAIL_LOCAL_SPECIALS = ".!#$%&'*+/=?^_`{|}~-"
private const val DISALLOWED_URI_CHARS = "<>\"{}|\\^`"
private val URI_SCHEME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*$""")
private val JSON_NUMBER_REGEX = Regex("""^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?$""")
