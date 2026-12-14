package cc.noharry.agent.spi

import cc.noharry.agent.spi.model.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class JvmCompatContractsTest {
    @Test
    fun runtimeEvidenceConfigJvmHelperRoundTripsFile() {
        val dir = File("/tmp/agent-evidence-root")
        val config = RuntimeEvidenceConfig(
            storageRoot = dir,
            enabledProbePackIds = setOf("bench_core"),
            casePackId = "case-1",
            promptSha256 = "a".repeat(64),
        )
        assertEquals(dir.path, config.storageRootPath)
        assertEquals(dir, config.storageRoot)
        assertEquals(setOf("bench_core"), config.enabledProbePackIds)
        assertEquals("case-1", config.casePackId)
        assertEquals("a".repeat(64), config.promptSha256)
    }

    @Test
    fun pureKotlinSha256MatchesJvmMessageDigestAcrossSizes() {
        val digest = MessageDigest.getInstance("SHA-256")
        val sizes = listOf(0, 1, 2, 3, 54, 55, 56, 57, 63, 64, 65, 119, 120, 127, 128, 129, 1024, 4099)
        for (size in sizes) {
            val payload = ByteArray(size) { i -> ((i * 31 + 17) and 0xff).toByte() }
            val expected = digest.digest(payload).joinToString("") { "%02x".format(it) }
            assertEquals("mismatch at size=$size", expected, sha256Hex(payload))
        }
    }
}
