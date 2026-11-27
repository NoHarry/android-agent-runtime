@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.projections.ThreadProjection
import cc.noharry.agent.runtime.log.records.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Parent references name the actual spawn record despite concurrent children and unrelated parent appends. */
internal abstract class ChildParentSequenceTest {
    abstract val driver: StoreDriver
    private val fixture by lazy { LogFixture(driver, LogFixture.QUICK, registered = { listOf(ThreadProjection, SubagentsProjection) }) }
    @After fun close() = fixture.close()

    @Test fun everyParallelChildNamesItsOwnCommittedParentRecord() = runBlocking {
        val parent = fixture.logs.create("parent", ThreadCreatedRecord("parent", 1, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)))
        val children = (1..12).map { index -> async(Dispatchers.IO) {
            val id = "child-$index"
            val call = "spawn-$index"
            fixture.logs.createChild(id, { seq ->
                ThreadCreatedRecord(id, 2, ThreadOrigin.SUBAGENT, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.DENY_ALL),
                    ParentRef("parent", seq, call, 1)).let(ThreadCreatedRecord::encode)
            }, parent, RecordType.SUBAGENT_SPAWNED, SubagentSpawnedRecord(id, label = id, task = "task", callId = call).let(SubagentSpawnedRecord::encode))
        } }
        val facts = async(Dispatchers.IO) { repeat(25) { parent.append(FactRecord("host", "tick", body = obj("n" to it))) }; parent.flushNow() }
        val made = children.awaitAll()
        facts.await()
        assertEquals(12, parent.read(SubagentsProjection) { it.children.size })
        made.forEach { result ->
            val reference = result.child.read(ThreadProjection) { checkNotNull(it.parent) }
            assertEquals(result.parentRecord.seq, reference.seq)
            assertTrue(parent.durableSeq >= reference.seq)
            val record = parent.records(reference.seq, reference.seq).toList().single()
            assertEquals(result.child.threadId, (record.payload() as SubagentSpawnedRecord).child)
            assertEquals(reference.callId, (record.payload() as SubagentSpawnedRecord).callId)
        }
        val records = parent.all()
        assertEquals(records.indices.map { it.toLong() }, records.map { it.seq })
        ProjectionTestHarness.check(parent, SubagentsProjection)
    }
}
