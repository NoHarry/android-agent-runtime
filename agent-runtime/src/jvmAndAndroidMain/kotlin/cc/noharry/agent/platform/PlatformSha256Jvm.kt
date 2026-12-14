package cc.noharry.agent.platform

import java.security.MessageDigest

actual object PlatformSha256 {
    actual fun digest(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance(ALGORITHM_SHA_256).digest(bytes)

    actual fun hex(bytes: ByteArray): String =
        digest(bytes).toLowerHex()
}

private const val ALGORITHM_SHA_256 = "SHA-256"
