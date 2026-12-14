package cc.noharry.agent.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH

@OptIn(ExperimentalForeignApi::class)
actual object PlatformSha256 {
    actual fun digest(bytes: ByteArray): ByteArray {
        val output = ByteArray(CC_SHA256_DIGEST_LENGTH)
        output.usePinned { outPinned ->
            val outPtr = outPinned.addressOf(0).reinterpret<UByteVar>()
            if (bytes.isEmpty()) {
                CC_SHA256(null, 0u, outPtr)
            } else {
                bytes.usePinned { inPinned ->
                    CC_SHA256(inPinned.addressOf(0), bytes.size.toUInt(), outPtr)
                }
            }
        }
        return output
    }

    actual fun hex(bytes: ByteArray): String =
        digest(bytes).toLowerHex()
}
