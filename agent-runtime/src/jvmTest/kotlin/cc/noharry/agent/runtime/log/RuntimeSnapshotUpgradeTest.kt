@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.log.store.SnapshotRow
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeSnapshotUpgradeTest {
    @Test fun openingAndClosingTheFacadeActuallyUpgradesTheOldSnapshot() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(ItemsProjection) }).use { fixture ->
            val seeded = fixture.create(data = RecordCodecs.encode(ThreadCreatedRecord(LogFixture.THREAD, 1,
                ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))))
            val span = SpanRef("span", "turn")
            seeded.append(RunStartedRecord(RunKind.RECORDED, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            seeded.append(UserMessageRecord("input"), span)
            seeded.append(RunFinishedRecord(TurnStatus.COMPLETED, "reply", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
            fixture.logs.close()
            fixture.raw().use { raw ->
                val old = raw.snapshots(seeded.logId).filter { it.projection == ItemsProjection.id }.map {
                    SnapshotRow(it.log, it.projection, it.part, 2, it.seq, it.fromSeq, it.state)
                }
                assertTrue(old.isNotEmpty())
                raw.putSnapshot(seeded.logId, ItemsProjection.id, old)
            }
            RuntimeLogs.open(fixture.root, fixture.factory).use { runtime ->
                assertTrue(runtime.logs.open(LogFixture.THREAD)!!.read(ItemsProjection) { it.turns.size } == 1)
            }
            fixture.raw().use { raw ->
                val after = raw.snapshots(seeded.logId).filter { it.projection == ItemsProjection.id }
                assertTrue("recheck's prewarm must persist the new P4 snapshot: versions=${after.map { it.version }}",
                    after.isNotEmpty() && after.all { it.version == ItemsProjection.version })
            }
        }
    }

    /** G4: a P9 snapshot from before `deliveredSeq` (version 4) is not trusted, so a reload equals a fold from record 0. */
    @Test fun aSubagentsSnapshotWithoutDeliveredSeqIsFoldedAgain() {
        LogFixture(JdbcDriver, LogFixture.QUICK, registered = { listOf(SubagentsProjection) }).use { fixture ->
            val log = fixture.create()
            log.append(SubagentSpawnedRecord("child-a", label = "A", task = "first", callId = "call-a"))
            log.append(SubagentSettledRecord("child-a", SettledState.COMPLETED, result = "answer", usage = LoggedUsage()))
            log.append(SubagentDeliveredRecord(listOf("child-a"), DeliveredVia.DISCARD))
            log.flushNow()
            fixture.logs.close()
            fixture.raw().use { raw ->
                // As a build before deliveredSeq wrote it: the same state without the field, under its version 4.
                val old = raw.snapshots(log.logId).filter { it.projection == SubagentsProjection.id }.map {
                    val state = String(it.state, Charsets.UTF_8).replace(Regex(",?\"deliveredSeq\":\\d+"), "")
                    SnapshotRow(it.log, it.projection, it.part, 4, it.seq, it.fromSeq, state.toByteArray(Charsets.UTF_8))
                }
                assertTrue(old.size == 1 && "deliveredSeq" !in String(old.single().state, Charsets.UTF_8))
                raw.putSnapshot(log.logId, SubagentsProjection.id, old)
            }
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertTrue(reopened.read(SubagentsProjection) { it.children.getValue("child-a").delivered })
            ProjectionTestHarness.check(reopened, SubagentsProjection)
        }
    }
}
