package cc.noharry.agent.spi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SessionEventTypeTest {
    @Test
    fun wireNamesAreLowercaseDotSeparatedAndRoundTrip() {
        assertEquals("", SessionEventType.UNKNOWN.wireName)
        assertEquals("thread.created", SessionEventType.THREAD_CREATED.wireName)
        assertEquals("tool.result", SessionEventType.TOOL_RESULT.wireName)
        assertEquals("delivery.done", SessionEventType.DELIVERY_DONE.wireName)

        val known = SessionEventType.entries.filter { it != SessionEventType.UNKNOWN }
        val wireNames = known.map { it.wireName }
        assertEquals(known.size, wireNames.toSet().size)

        for (type in known) {
            assertTrue(type.wireName.isNotEmpty())
            assertTrue(type.wireName.all { it in 'a'..'z' || it == '.' })
            assertEquals(type, SessionEventType.of(type.wireName))
        }
    }

    @Test
    fun unknownWireNameResolvesToUnknown() {
        assertEquals(SessionEventType.UNKNOWN, SessionEventType.of(""))
        assertEquals(SessionEventType.UNKNOWN, SessionEventType.of("future.record"))
        assertEquals(SessionEventType.UNKNOWN, SessionEventType.of("THREAD.CREATED"))
    }

    @Test
    fun runtimeEvidenceConfigUsesCommonStorageRootPath() {
        val config = RuntimeEvidenceConfig(storageRootPath = "/tmp/evidence")
        assertEquals("/tmp/evidence", config.storageRootPath)
        assertEquals(emptySet(), config.enabledProbePackIds)
        assertEquals("none", config.casePackId)
        assertEquals(null, config.promptSha256)
    }
}
