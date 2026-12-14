package cc.noharry.agent.appserver.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Verifies the build-time generated [EmbeddedServicesCatalog] matches the authored `services.json` resource byte-for-byte. */
class EmbeddedCatalogParityJvmTest {
    @Test
    fun embeddedJsonMatchesServicesJsonClasspathResourceExactly() {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(CoreServiceCatalog.RESOURCE)) {
            "Missing classpath resource ${CoreServiceCatalog.RESOURCE}"
        }
        val resourceText = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        assertEquals(resourceText, CoreServiceCatalog.embeddedJson)
        assertNotNull(CoreServiceCatalog.serviceOrNull("deepseek"))
    }
}
