@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.projections.RunsProjection
import cc.noharry.agent.runtime.log.projections.UsageProjection
import cc.noharry.agent.runtime.log.records.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DeferredProjectionCloseSnapshotTest {
    @Test fun lastClosePersistsPendingCoreReducersThatMustReadAnAlreadyCommittedBlob() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            RuntimeLogs.open(fixture.root, fixture.factory,
                settings = LogFixture.QUICK.copy(snapshotRecords = 1000, lingerMillis = 60_000)).use { runtime ->
                val salt = "independent synthetic salt ".repeat(2200)
                val log = runtime.logs.create(LogFixture.THREAD, RecordCodecs.encode(ThreadCreatedRecord(LogFixture.THREAD, 1,
                    ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK))))
                val started = log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK,
                    ledgerSalt = salt, zoneOffsetMin = 17), SpanRef("pending", "turn"))
                log.flushNow()
                assertEquals(started.seq, log.durableSeq)
                val pending = ThreadLog::class.java.getDeclaredField("pendingBlobs").also { it.isAccessible = true }
                assertTrue("The blob must be committed and absent from pending memory",
                    eventually { (pending.get(log) as Map<*, *>).isEmpty() })
                assertTrue("The salt must actually be stored as a blob", runtime.logs.storage().blobHashes(log.logId).isNotEmpty())
                // No P6/P7 state or encoding is read before the facade's final close.
                runtime.close()
                fixture.raw().use { raw ->
                    val rows = raw.snapshots(log.logId)
                    for (projection in listOf(RunsProjection, UsageProjection)) {
                        val saved = rows.filter { it.projection == projection.id }
                        assertTrue("Final close must retain ${projection.id} at the latest committed seq", saved.isNotEmpty())
                        assertTrue(saved.all { it.seq == started.seq && it.version == projection.version })
                    }
                    val runs = RunsProjection.decode(Json.parseToJsonElement(rows.single { it.projection == RunsProjection.id }.state.decodeToString()))
                    assertEquals(salt, runs.span("pending")!!.ledgerSalt)
                    val usage = UsageProjection.decode(Json.parseToJsonElement(rows.single { it.projection == UsageProjection.id }.state.decodeToString()))
                    assertEquals("pending", usage.span)
                    assertEquals(17, usage.spanOffset)
                }
                RuntimeLogs.open(fixture.root, fixture.factory).use { reopened ->
                    val restored = reopened.logs.open(LogFixture.THREAD)!!
                    assertEquals(salt, restored.read(RunsProjection) { it.span("pending")!!.ledgerSalt })
                    assertEquals(0L, restored.read(UsageProjection) { it.total.requests })
                    assertTrue(restored.lastSeq >= started.seq) // Opening repairs the intentionally unfinished span.
                }
            }
        }
    }
}
