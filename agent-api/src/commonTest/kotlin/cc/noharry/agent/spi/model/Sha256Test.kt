package cc.noharry.agent.spi.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Sha256Test {
    @Test
    fun matchesNistShortAndMultiBlockVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".encodeToByteArray()),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256Hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        assertEquals(
            "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1",
            sha256Hex(
                "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu"
                    .encodeToByteArray(),
            ),
        )
    }

    @Test
    fun matchesNistBlockBoundaryAndOneMillionAVector() {
        // 55 bytes fits in a single 64-byte padded block (55 + 1 + 8 = 64).
        assertEquals(
            "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318",
            sha256Hex("a".repeat(55).encodeToByteArray()),
        )
        // 64 bytes requires a second block solely for padding + length.
        assertEquals(
            "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb",
            sha256Hex("a".repeat(64).encodeToByteArray()),
        )
        // NIST FIPS 180-4 / CAVP long message vector: 1,000,000 repetitions of 'a'.
        val millionA = ByteArray(1_000_000) { 'a'.code.toByte() }
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            sha256Hex(millionA),
        )
    }

    @Test
    fun matchesAllByteValuesVector() {
        val allBytes = ByteArray(256) { it.toByte() }
        assertEquals(
            "40aff2e9d2d8922e47afd4648e6967497158785fbd1da870e7110266bf944880",
            sha256Hex(allBytes),
        )
    }

    @Test
    fun validatesLowercaseSha256HexFormat() {
        val valid = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertTrue(isLowercaseSha256Hex(valid))
        assertFalse(isLowercaseSha256Hex(valid.uppercase()))
        assertFalse(isLowercaseSha256Hex(valid.dropLast(1)))
        assertFalse(isLowercaseSha256Hex(valid + "0"))
        assertFalse(isLowercaseSha256Hex("g" + valid.drop(1)))
    }
}
