@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class RuntimeCloseOwnershipTest {
    @Test fun firstFacadeCleanupDoesNotCloseTheSharedStoreAndTheLastCloseSavesItsOwnProjection() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val alpha = HostProjection(Count("alpha"))
            val beta = HostProjection(Count("beta"))
            val suppliers = listOf({ listOf(SECRET) })
            val first = RuntimeLogs.open(fixture.root, fixture.factory, secrets = suppliers,
                projections = listOf(HostRegistration(alpha, true, false)))
            val second = RuntimeLogs.open(fixture.root, fixture.factory, secrets = suppliers,
                projections = listOf(HostRegistration(beta, true, false)))
            try {
                val log = create(first)
                log.append(RecordType.FACT, obj("ns" to "fixture", "kind" to "one", "body" to obj("text" to "before")))
                first.close()
                assertNull(second.logs.registered(alpha.id, log.threadId))
                assertNotNull(second.logs.registered(beta.id, log.threadId))
                val appended = log.append(RecordType.FACT, obj("ns" to "fixture", "kind" to "two", "body" to obj("text" to SECRET)))
                assertFalse(appended.data.toString().contains(SECRET))
                val expected = log.read(beta) { beta.stateOf(it) }
                assertEquals((log.lastSeq + 1).toInt(), expected)
                log.flushNow()
                second.close()
                fixture.raw().use { raw ->
                    val saved = raw.snapshots(log.logId).filter { it.projection == beta.id }
                    assertTrue(saved.isNotEmpty())
                    assertTrue(saved.all { it.seq == log.lastSeq && it.version == beta.version })
                }
                RuntimeLogs.open(fixture.root, fixture.factory, projections = listOf(HostRegistration(beta, true, false))).use { reopened ->
                    assertEquals(expected, reopened.logs.open(LogFixture.THREAD)!!.read(beta) { beta.stateOf(it) })
                }
            } finally { first.close(); second.close() }
        }
    }

    @Test fun anExceptionalHoldStillDropsOwnedRegistrationsAndCredentialsAndClosesOnlyOnce() {
        val logs = ThreadLogs.inMemory()
        val closes = AtomicInteger()
        val constructor = RuntimeLogs::class.java.declaredConstructors.single { it.parameterCount == 4 }.also { it.isAccessible = true }
        val failing = AutoCloseable { closes.incrementAndGet(); error("review close failure") }
        val runtime = constructor.newInstance(logs, failing, emptyList<LegacyDataCleanup.Target>(), emptyList<HostRegistration>()) as RuntimeLogs
        try {
            runtime.redact(listOf({ listOf(SECRET) }))
            assertNotNull(logs.registered("items", LogFixture.THREAD))
            assertTrue(logs.secrets.current().isNotEmpty())
            try { runtime.close(); fail("The hold failure must remain observable") } catch (_: IllegalStateException) { }
            assertNull(logs.registered("items", LogFixture.THREAD))
            assertTrue(logs.secrets.current().isEmpty())
            runtime.close()
            assertEquals(1, closes.get())
        } finally { logs.close() }
    }

    private fun create(runtime: RuntimeLogs) = runtime.logs.create(LogFixture.THREAD,
        RecordCodecs.encode(ThreadCreatedRecord(LogFixture.THREAD, 1, ThreadOrigin.USER,
            ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))))

    private class Count(override val id: String) : LogProjection<Int> {
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, event: SessionEvent) = state + 1
        override fun encode(state: Int) = JsonPrimitive(state).toString()
        override fun decode(text: String) = Json.parseToJsonElement(text).jsonPrimitive.int
    }
    private companion object { const val SECRET = "review-placeholder-credential-123" }
}
