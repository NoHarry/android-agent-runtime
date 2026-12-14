package cc.noharry.agent.platform

/** Platform-backed SHA-256 hashing primitive without ThreadLocal state. */
expect object PlatformSha256 {
    fun digest(bytes: ByteArray): ByteArray

    fun hex(bytes: ByteArray): String
}

internal fun ByteArray.toLowerHex(): String {
    val out = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and BYTE_MASK
        out[index * 2] = HEX_DIGITS[value ushr 4]
        out[index * 2 + 1] = HEX_DIGITS[value and LOW_NIBBLE_MASK]
    }
    return out.concatToString()
}

private const val HEX_DIGITS = "0123456789abcdef"
private const val BYTE_MASK = 0xFF
private const val LOW_NIBBLE_MASK = 0x0F
