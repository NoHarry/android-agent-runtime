package cc.noharry.agent.models.crypto

import cc.noharry.agent.models.ModelAuth
import cc.noharry.agent.transport.HttpRequest

/**
 * Pure-Kotlin Multiplatform AWS Signature Version 4 (`AWS4-HMAC-SHA256`) request signer with
 * FIPS-180-4 SHA-256 and RFC-2104 HMAC-SHA256. Zero JVM/OpenSSL/iOS platform dependencies.
 */
internal object AwsSigV4Signer {
    fun sign(
        request: HttpRequest,
        auth: ModelAuth.AwsSigV4,
        service: String,
        epochMillis: Long,
    ): HttpRequest {
        val (host, canonicalPath, canonicalQuery) = parseHttpTarget(request.url)
        val (dateStamp, amzDate) = formatAwsUtcTimestamps(epochMillis)
        val payloadHash = sha256Hex(request.body ?: ByteArray(0))
        val mergedHeaders = linkedMapOf<String, String>()
        request.headers.forEach { (k, v) -> mergedHeaders[k.lowercase()] = v.trim() }
        mergedHeaders["host"] = host
        mergedHeaders["x-amz-date"] = amzDate
        mergedHeaders["x-amz-content-sha256"] = payloadHash
        auth.sessionToken?.takeIf { it.isNotBlank() }?.let { mergedHeaders["x-amz-security-token"] = it }

        val sortedKeys = mergedHeaders.keys.sorted()
        val canonicalHeaders = sortedKeys.joinToString("\n") { k -> "$k:${collapseSpaces(mergedHeaders.getValue(k))}" } + "\n"
        val signedHeaders = sortedKeys.joinToString(";")
        val canonicalRequest = listOf(
            request.method.uppercase(),
            canonicalPath,
            canonicalQuery,
            canonicalHeaders,
            signedHeaders,
            payloadHash,
        ).joinToString("\n")

        val credentialScope = "$dateStamp/${auth.region}/$service/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$credentialScope\n${sha256Hex(canonicalRequest.encodeToByteArray())}"
        val signingKey = deriveSigningKey(auth.secretAccessKey, dateStamp, auth.region, service)
        val signature = toHexLower(hmacSha256(signingKey, stringToSign.encodeToByteArray()))
        val authorization = "AWS4-HMAC-SHA256 Credential=${auth.accessKeyId}/$credentialScope, SignedHeaders=$signedHeaders, Signature=$signature"

        val outHeaders = LinkedHashMap(request.headers)
        outHeaders["x-amz-date"] = amzDate
        outHeaders["x-amz-content-sha256"] = payloadHash
        auth.sessionToken?.takeIf { it.isNotBlank() }?.let { outHeaders["x-amz-security-token"] = it }
        outHeaders["Authorization"] = authorization
        return request.copy(headers = outHeaders)
    }

    internal fun sha256(input: ByteArray): ByteArray {
        val h = intArrayOf(
            0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6,
            0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
        )
        val padded = padSha256(input)
        val w = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            compressSha256Block(padded, offset, w, h)
            offset += 64
        }
        return intsToBigEndianBytes(h)
    }

    internal fun sha256Hex(input: ByteArray): String = toHexLower(sha256(input))

    internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val normalizedKey = if (key.size > 64) sha256(key) else key
        val oPad = ByteArray(64) { i -> ((if (i < normalizedKey.size) normalizedKey[i].toInt() else 0) xor 0x5c).toByte() }
        val iPad = ByteArray(64) { i -> ((if (i < normalizedKey.size) normalizedKey[i].toInt() else 0) xor 0x36).toByte() }
        val inner = sha256(iPad + data)
        return sha256(oPad + inner)
    }

    internal fun formatAwsUtcTimestamps(epochMillis: Long): Pair<String, String> {
        val totalSeconds = floorDiv(epochMillis, 1000L)
        val days = floorDiv(totalSeconds, 86_400L)
        val secOfDay = (totalSeconds - days * 86_400L).toInt()
        val (year, month, day) = civilFromDays(days)
        val hour = secOfDay / 3600
        val minute = (secOfDay % 3600) / 60
        val second = secOfDay % 60
        val dateStamp = "${pad4(year)}${pad2(month)}${pad2(day)}"
        val amzDate = "${dateStamp}T${pad2(hour)}${pad2(minute)}${pad2(second)}Z"
        return dateStamp to amzDate
    }

    private fun deriveSigningKey(secretKey: String, dateStamp: String, region: String, service: String): ByteArray {
        val kDate = hmacSha256("AWS4$secretKey".encodeToByteArray(), dateStamp.encodeToByteArray())
        val kRegion = hmacSha256(kDate, region.encodeToByteArray())
        val kService = hmacSha256(kRegion, service.encodeToByteArray())
        return hmacSha256(kService, "aws4_request".encodeToByteArray())
    }

    private fun parseHttpTarget(url: String): Triple<String, String, String> {
        val afterScheme = url.substringAfter("://")
        val pathStart = afterScheme.indexOf('/')
        val host = (if (pathStart < 0) afterScheme else afterScheme.substring(0, pathStart)).lowercase()
        val rawPathAndQuery = if (pathStart < 0) "/" else afterScheme.substring(pathStart)
        val qIdx = rawPathAndQuery.indexOf('?')
        val rawPath = if (qIdx < 0) rawPathAndQuery else rawPathAndQuery.substring(0, qIdx)
        val rawQuery = if (qIdx < 0) "" else rawPathAndQuery.substring(qIdx + 1)
        val canonicalPath = rawPath.split('/').joinToString("/") { seg -> awsUriEncode(seg) }.ifEmpty { "/" }
        val canonicalQuery = canonicalizeQuery(rawQuery)
        return Triple(host, canonicalPath, canonicalQuery)
    }

    private fun canonicalizeQuery(rawQuery: String): String {
        if (rawQuery.isEmpty()) return ""
        return rawQuery.split('&').filter { it.isNotEmpty() }.map { part ->
            val eq = part.indexOf('=')
            val k = if (eq < 0) part else part.substring(0, eq)
            val v = if (eq < 0) "" else part.substring(eq + 1)
            awsUriEncode(k) to awsUriEncode(v)
        }.sortedWith(compareBy({ it.first }, { it.second })).joinToString("&") { "${it.first}=${it.second}" }
    }

    private fun awsUriEncode(raw: String): String = buildString(raw.length) {
        for (b in raw.encodeToByteArray()) {
            val u = b.toInt() and 0xFF
            val ch = u.toChar()
            if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch in "-._~") {
                append(ch)
            } else {
                append('%').append(HEX_UPPER[u ushr 4]).append(HEX_UPPER[u and 0x0F])
            }
        }
    }

    private fun collapseSpaces(value: String): String = value.trim().replace(Regex(" +"), " ")

    private fun padSha256(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8L
        val paddedLen = ((input.size + 9 + 63) / 64) * 64
        val out = ByteArray(paddedLen)
        input.copyInto(out)
        out[input.size] = 0x80.toByte()
        for (i in 0 until 8) {
            out[paddedLen - 8 + i] = ((bitLen ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        return out
    }

    private fun compressSha256Block(buf: ByteArray, off: Int, w: IntArray, h: IntArray) {
        for (i in 0 until 16) {
            val p = off + i * 4
            w[i] = ((buf[p].toInt() and 0xFF) shl 24) or ((buf[p + 1].toInt() and 0xFF) shl 16) or
                ((buf[p + 2].toInt() and 0xFF) shl 8) or (buf[p + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
        var e = h[4]; var f = h[5]; var g = h[6]; var k = h[7]
        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = k + s1 + ch + SHA256_K[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            k = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += k
    }

    private fun intsToBigEndianBytes(ints: IntArray): ByteArray = ByteArray(ints.size * 4).also { out ->
        for (i in ints.indices) {
            val v = ints[i]
            out[i * 4] = (v ushr 24).toByte()
            out[i * 4 + 1] = (v ushr 16).toByte()
            out[i * 4 + 2] = (v ushr 8).toByte()
            out[i * 4 + 3] = v.toByte()
        }
    }

    private fun toHexLower(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val u = b.toInt() and 0xFF
            append(HEX_LOWER[u ushr 4]).append(HEX_LOWER[u and 0x0F])
        }
    }

    private fun civilFromDays(daysSince1970: Long): Triple<Int, Int, Int> {
        val z = daysSince1970 + 719_468L
        val era = (if (z >= 0) z else z - 146_096L) / 146_097L
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L
        val y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
        val m = (mp + if (mp < 10L) 3L else -9L).toInt()
        val year = (y + if (m <= 2) 1L else 0L).toInt()
        return Triple(year, m, d)
    }

    private fun floorDiv(a: Long, b: Long): Long {
        var r = a / b
        if ((a xor b) < 0L && r * b != a) r--
        return r
    }

    private fun pad2(n: Int): String = n.toString().padStart(2, '0')
    private fun pad4(n: Int): String = n.toString().padStart(4, '0')

    private const val HEX_UPPER = "0123456789ABCDEF"
    private const val HEX_LOWER = "0123456789abcdef"

    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
        -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
        -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
        -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
    )
}
