@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.noharry.agent.mcp.auth

import cc.noharry.agent.platform.PlatformSha256
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * Generated PKCE (RFC 7636) verifier/challenge pair using the mandatory OAuth 2.1 `S256` method.
 * [toString] always redacts [codeVerifier].
 */
data class PkcePair(
    val codeVerifier: String,
    val codeChallenge: String,
    val codeChallengeMethod: String = PkceGenerator.METHOD_S256,
) {
    override fun toString(): String =
        "PkcePair(codeVerifier=<redacted>, codeChallenge=$codeChallenge, codeChallengeMethod=$codeChallengeMethod)"
}

/**
 * Pure-KMP PKCE `S256` and CSRF `state` nonce generator.
 *
 * Uses cryptographically secure platform entropy via `kotlin.uuid.Uuid.random()` mixed through
 * [PlatformSha256.digest] and Base64URL encoding without padding (RFC 7636 §4.1-4.2).
 */
class PkceGenerator(
    private val randomBytes: (Int) -> ByteArray = ::defaultSecureRandomBytes,
) {
    /**
     * Generates a fresh [PkcePair] with a verifier of length 43..128 characters and its `S256` challenge.
     * [byteLength] defaults to 32 bytes (256 bits -> 43 Base64URL characters).
     */
    fun generate(byteLength: Int = DEFAULT_VERIFIER_BYTES): PkcePair {
        require(byteLength in MIN_VERIFIER_BYTES..MAX_VERIFIER_BYTES) {
            "PKCE verifier entropy length must be in $MIN_VERIFIER_BYTES..$MAX_VERIFIER_BYTES bytes."
        }
        val verifier = encodeBase64UrlNoPadding(randomBytes(byteLength))
        requireValidVerifier(verifier)
        return PkcePair(
            codeVerifier = verifier,
            codeChallenge = deriveS256Challenge(verifier),
            codeChallengeMethod = METHOD_S256,
        )
    }

    /** Generates a high-entropy URL-safe `state` nonce for CSRF protection during authorization redirects. */
    fun generateState(byteLength: Int = DEFAULT_STATE_BYTES): String {
        require(byteLength >= MIN_STATE_BYTES) { "OAuth state entropy must be at least $MIN_STATE_BYTES bytes." }
        return encodeBase64UrlNoPadding(randomBytes(byteLength))
    }

    companion object {
        const val METHOD_S256 = "S256"
        const val MIN_VERIFIER_LENGTH = 43
        const val MAX_VERIFIER_LENGTH = 128
        const val DEFAULT_VERIFIER_BYTES = 32
        const val MIN_VERIFIER_BYTES = 32
        const val MAX_VERIFIER_BYTES = 96
        const val DEFAULT_STATE_BYTES = 24
        const val MIN_STATE_BYTES = 16

        private val base64UrlNoPad = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /** Computes `BASE64URL-ENCODE(SHA256(ASCII(codeVerifier)))` without padding per RFC 7636 §4.2. */
        fun deriveS256Challenge(codeVerifier: String): String {
            requireValidVerifier(codeVerifier)
            val digest = PlatformSha256.digest(codeVerifier.encodeToByteArray())
            return encodeBase64UrlNoPadding(digest)
        }

        internal fun encodeBase64UrlNoPadding(bytes: ByteArray): String = base64UrlNoPad.encode(bytes)

        private fun requireValidVerifier(verifier: String) {
            require(verifier.length in MIN_VERIFIER_LENGTH..MAX_VERIFIER_LENGTH) {
                "PKCE code_verifier length ${verifier.length} must be within $MIN_VERIFIER_LENGTH..$MAX_VERIFIER_LENGTH."
            }
            require(verifier.all(::isPkceUnreservedChar)) {
                "PKCE code_verifier contains characters outside RFC 7636 unreserved set."
            }
        }

        private fun isPkceUnreservedChar(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~'
    }
}

private fun defaultSecureRandomBytes(size: Int): ByteArray {
    val result = ByteArray(size)
    var offset = 0
    while (offset < size) {
        // Hash two OS-CSPRNG UUIDs (244 random bits) per 32-byte block to produce uniform bytes without fixed version bits.
        val seed = Uuid.random().toByteArray() + Uuid.random().toByteArray()
        val block = PlatformSha256.digest(seed)
        val count = minOf(block.size, size - offset)
        block.copyInto(result, destinationOffset = offset, startIndex = 0, endIndex = count)
        offset += count
    }
    return result
}

/** Constant-time string comparison for OAuth `state` verification. */
internal fun constantTimeEquals(a: String, b: String): Boolean {
    val aBytes = a.encodeToByteArray()
    val bBytes = b.encodeToByteArray()
    var diff = aBytes.size xor bBytes.size
    val minLen = minOf(aBytes.size, bBytes.size)
    for (i in 0 until minLen) {
        diff = diff or (aBytes[i].toInt() xor bBytes[i].toInt())
    }
    return diff == 0
}
