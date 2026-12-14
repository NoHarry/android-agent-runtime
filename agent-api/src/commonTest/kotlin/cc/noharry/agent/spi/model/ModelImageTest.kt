package cc.noharry.agent.spi.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ModelImageTest {
    @Test
    fun computesSha256AndUsesContentEqualityAcrossDistinctByteArrays() {
        val first = ModelImage(
            bytes = byteArrayOf(1, 2, 3, 4),
            mediaType = "image/png",
            sourcePath = "capture/frame.png",
        )
        val second = ModelImage(
            bytes = byteArrayOf(1, 2, 3, 4),
            mediaType = "image/png",
            sourcePath = "capture/frame.png",
        )

        assertEquals(sha256Hex(byteArrayOf(1, 2, 3, 4)), first.sha256)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertTrue(first.toString().contains(first.sha256))
        assertTrue(first.toString().contains("byteCount=4"))
    }

    @Test
    fun distinguishesImagesBySha256MediaTypeSourcePathOrDetail() {
        val base = ModelImage(byteArrayOf(1, 2, 3), "image/png", "a.png", "auto")
        assertNotEquals(base, ModelImage(byteArrayOf(1, 2, 4), "image/png", "a.png", "auto"))
        assertNotEquals(base, ModelImage(byteArrayOf(1, 2, 3), "image/jpeg", "a.png", "auto"))
        assertNotEquals(base, ModelImage(byteArrayOf(1, 2, 3), "image/png", "b.png", "auto"))
        assertNotEquals(base, ModelImage(byteArrayOf(1, 2, 3), "image/png", "a.png", "high"))
    }

    @Test
    fun acceptsPrecomputedSha256AndRejectsInvalidDigest() {
        val raw = "abc".encodeToByteArray()
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val precomputed = ModelImage(raw, "image/webp", "photo.webp", "low", sha256 = digest)
        assertEquals(digest, precomputed.sha256)

        assertFailsWith<IllegalArgumentException> {
            ModelImage(raw, "image/webp", "photo.webp", sha256 = digest.uppercase())
        }
        assertFailsWith<IllegalArgumentException> {
            ModelImage(raw, "image/webp", "photo.webp", sha256 = "short")
        }
        assertFailsWith<IllegalArgumentException> {
            ModelImage(ByteArray(0), "image/png", "empty.png")
        }
    }

    @Test
    fun fingerprintCapturesCompactMetadataWithoutBytes() {
        val image = ModelImage(
            bytes = "abc".encodeToByteArray(),
            mediaType = "image/jpeg",
            sourcePath = "camera/1.jpg",
            detail = "high",
        )
        val fp = image.fingerprint()
        assertEquals(
            ModelImageFingerprint(
                sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                mediaType = "image/jpeg",
                byteCount = 3,
                sourcePath = "camera/1.jpg",
                detail = "high",
            ),
            fp,
        )

        val defaultFp = ModelImageFingerprint(
            sha256 = fp.sha256,
            mediaType = "image/png",
            byteCount = 12,
        )
        assertEquals(null, defaultFp.sourcePath)
        assertEquals("auto", defaultFp.detail)
    }

    @Test
    fun fingerprintRejectsInvalidInputs() {
        val validSha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertFailsWith<IllegalArgumentException> {
            ModelImageFingerprint(sha256 = "not-a-sha", mediaType = "image/png", byteCount = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            ModelImageFingerprint(sha256 = validSha, mediaType = "image/png", byteCount = -1)
        }
    }
}
