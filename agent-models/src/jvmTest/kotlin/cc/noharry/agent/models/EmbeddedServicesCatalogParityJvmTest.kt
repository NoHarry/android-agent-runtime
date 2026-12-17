package cc.noharry.agent.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies the build-time generated [EmbeddedServicesCatalog] matches `services.json` byte-for-byte. */
class EmbeddedServicesCatalogParityJvmTest {
    @Test
    fun embeddedJsonMatchesServicesJsonResourceByteForByte() {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(EmbeddedServicesCatalog.RESOURCE)) {
            "Missing classpath resource ${EmbeddedServicesCatalog.RESOURCE}"
        }
        val resourceText = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        assertEquals(resourceText, EmbeddedServicesCatalog.json)
        assertTrue("\"services\"" in EmbeddedServicesCatalog.json)
    }
}
