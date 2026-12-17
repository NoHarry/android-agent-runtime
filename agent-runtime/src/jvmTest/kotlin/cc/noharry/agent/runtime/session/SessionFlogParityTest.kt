@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.Usage
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.subagent.SubagentReportStatus
import cc.noharry.agent.runtime.subagent.SubagentSettleRequest
import cc.noharry.agent.runtime.subagent.SubagentSpawnRequest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest

/** Proves identical V2 session, extension, and subagent durability semantics on `MemorySessionStore` and on-disk `FlogSessionStore`. */
class SessionFlogParityTest {
    @Test
    fun sessionExtensionAndSubagentRestartParityOnMemoryStore() = runTest {
        val store = MemorySessionStore()
        verifyEndToEndRestartScenario(backgroundScope, openStore = { store }, closeStore = { })
        store.close()
    }

    @Test
    fun sessionExtensionAndSubagentRestartParityOnDiskFlogStore() = runTest {
        val dir = Files.createTempDirectory("v2-session-flog-parity").toFile()
        try {
            verifyEndToEndRestartScenario(
                backgroundScope,
                openStore = { FlogSessionStore(dir.absolutePath, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC)) },
                closeStore = { it.close() },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun verifyEndToEndRestartScenario(
        scope: CoroutineScope,
        openStore: () -> SessionStore,
        closeStore: suspend (SessionStore) -> Unit,
    ) {
        val clock = longArrayOf(10_000L)
        val (rootId, reportKey) = seedBeforeRestart(scope, openStore, closeStore, clock)
        verifyAfterRestartAndTombstone(scope, openStore, closeStore, clock, rootId, reportKey)
    }

    private suspend fun seedBeforeRestart(
        scope: CoroutineScope,
        openStore: () -> SessionStore,
        closeStore: suspend (SessionStore) -> Unit,
        clock: LongArray,
    ): Pair<SessionId, String> {
        val s1 = openStore()
        val c1 = TreeCoordinator(s1, RecordRedactor(), scope, nowMillis = { ++clock[0] })
        val d1 = SessionDirectory(c1)
        val sub1 = SubagentCoordinator(c1, d1)
        val root = d1.createSession(SessionOptions(sessionId = SessionId("s-parity"), alias = "car-main", title = "Car"))
        val treeId = TreeId(root.id.value)
        assertIs<CommitResult.Committed>(
            c1.contributeExtension(
                treeId,
                ExtensionContribution(
                    operationId = "ext-1", streamId = root.id.value, durability = ExtensionDurability.BARRIER,
                    events = listOf(ExtensionEventRecord("board", "posted", """{"k":"v"}""")),
                ),
            ),
        )
        val child1 = sub1.spawnChild(SubagentSpawnRequest(treeId, root.id, "call-1", "check tires"))
        val report = sub1.settleChild(
            SubagentSettleRequest(treeId, root.id, child1.childSessionId, SubagentReportStatus.COMPLETED, "34 psi", usage = Usage(5, 3)),
        )
        assertEquals(1, sub1.claimPendingReports(treeId, root.id, "wait-1", TurnId("t1"), "sp1").size)
        c1.quiesceAll()
        closeStore(s1)
        return root.id to report.reportKey
    }

    private suspend fun verifyAfterRestartAndTombstone(
        scope: CoroutineScope,
        openStore: () -> SessionStore,
        closeStore: suspend (SessionStore) -> Unit,
        clock: LongArray,
        rootId: SessionId,
        reportKey: String,
    ) {
        val treeId = TreeId(rootId.value)
        val s2 = openStore()
        val c2 = TreeCoordinator(s2, RecordRedactor(), scope, nowMillis = { ++clock[0] })
        val d2 = SessionDirectory(c2)
        val sub2 = SubagentCoordinator(c2, d2)

        assertEquals("Car", d2.openByAlias("car-main").title)
        assertEquals(listOf(reportKey), sub2.inspectPendingReports(treeId, rootId).map { it.reportKey })
        assertEquals(1, sub2.claimPendingReports(treeId, rootId, "wait-2", TurnId("t2"), "sp2").size)
        assertTrue(sub2.acknowledgeDelivery(treeId, rootId, reportKey, "wait-2", TurnId("t2"), "sp2", reportTurnCreated = true))
        assertTrue(sub2.inspectPendingReports(treeId, rootId).isEmpty())

        val child2 = sub2.spawnChild(SubagentSpawnRequest(treeId, rootId, "call-2", "check oil"))
        assertEquals("sub-2", child2.localId)
        assertTrue(d2.deleteSession(rootId))
        c2.quiesceAll()
        closeStore(s2)

        val s3 = openStore()
        val c3 = TreeCoordinator(s3, RecordRedactor(), scope, nowMillis = { ++clock[0] })
        assertFailsWith<NoSuchElementException> { SessionDirectory(c3).openSession(rootId) }
        c3.quiesceAll()
        closeStore(s3)
    }
}
