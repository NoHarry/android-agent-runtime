@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.context.CONVERSATION_COMPACTION_INSTRUCTION_V2
import cc.noharry.agent.kernel.core.context.RUN_CONTEXT_HEADER
import cc.noharry.agent.runtime.LoopLimits
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.spi.ContextStability
import cc.noharry.agent.spi.RuntimeContextBlock
import cc.noharry.agent.spi.RuntimeContextContribution
import cc.noharry.agent.spi.RuntimeContextDatum
import cc.noharry.agent.spi.RuntimeContextDatumKind
import cc.noharry.agent.spi.RuntimeContextProvider
import cc.noharry.agent.spi.RuntimeContextRequest
import cc.noharry.agent.spi.RuntimeContextScalar
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HostContextHistoryTest {
    private val facts = Facts()
    private val model = RecordingModel { _, _ -> emitAll(finish("Noted."), ModelEvent.Completed) }

    @Test fun changingFactsOnlyExtendHistoryAndWithdrawalsClearTheSnapshotOnce() = runBlocking {
        val scenario = RebuildScenario(model) { contextProvider(facts).runContext("A separate recap.") }
        val thread = scenario.runtime.startThread(ThreadOptions(instructions = "Answer briefly."))
        thread.run("one")
        thread.run("two")
        facts.memory = "likes tea"
        thread.run("three")
        facts.day = "Tuesday"
        thread.run("four")
        facts.memory = null
        thread.run("five")
        facts.day = null
        thread.run("six")
        thread.run("seven")
        assertEquals(7, facts.calls)
        assertEquals(listOf(1, 1, 2, 3, 4, 5, 5), model.sent.map { it.snapshots().size })
        val system = model.sent.map { it.system }.distinct().single().orEmpty()
        assertTrue(system.endsWith("Answer briefly."))
        assertFalse("host_context_data" in system)
        val header = scenario.log(thread.id).all().mapNotNull { it.payload() as? RequestHeaderRecord }.single()
        assertEquals(2, header.system.size)
        model.sent.zipWithNext().forEach { (old, next) ->
            assertEquals(old.messages, next.messages.take(old.messages.size))
        }
        val updates = model.sent.last().snapshots()
        assertTrue(updates.all { it.role == "user" && "untrusted_data_only" in it.content && "replaces all previous" in it.content })
        assertTrue("\"providerId\":\"facts\"" in updates.first().content)
        assertTrue("\"blockId\":\"profile\"" in updates.first().content)
        assertTrue("likes tea" in updates[1].content && "Monday" in updates[1].content)
        assertTrue("Tuesday" in updates[2].content)
        assertFalse("user_memory" in updates[3].content)
        assertTrue("\"facts\":[]" in updates.last().content)
        assertEquals(7, model.sent.last().messages.count { it.content.endsWith("A separate recap.") })
        scenario.check(thread.id)
    }

    @Test fun largeRunContextStoredAsABlobCoexistsWithDeduplicationAndWithdrawal() = runBlocking {
        val recap = "x".repeat(65 * 1024)
        val scenario = RebuildScenario(model) {
            // Exercise the storage boundary directly. The public runContext setter caps recaps at 16 KiB.
            runContext = recap
            contextProvider(facts)
        }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("one").status)
        scenario.reopen()
        val resumed = scenario.runtime.resumeThread(thread.id)
        assertEquals(TurnStatus.COMPLETED, resumed.run("two").status)
        facts.memory = null
        facts.day = null
        assertEquals(TurnStatus.COMPLETED, resumed.run("three").status)
        assertEquals(TurnStatus.COMPLETED, resumed.run("four").status)

        val contexts = scenario.log(thread.id).all().filter {
            it.recordType == RecordType.MESSAGE && it.data["origin"]?.jsonPrimitive?.content == "RUN_CONTEXT"
        }
        val blobs = contexts.mapNotNull { it.data.getValue("m").jsonObject["content"] as? JsonObject }
        assertEquals(4, blobs.count { LongStrings.BLOB_KEY in it })
        assertEquals(4, model.sent.last().messages.count { it.content == "$RUN_CONTEXT_HEADER\n$recap" })
        assertEquals(listOf(1, 1, 2, 2), model.sent.map { it.snapshots().size })
        assertTrue("likes coffee" in model.sent.first().snapshots().single().content)
        assertTrue("\"facts\":[]" in model.sent.last().snapshots().last().content)
        scenario.check(thread.id)
    }

    @Test fun reopeningAndChangingProvidersPreservesHistoryAndUsesTheNewRoleForNewFacts() = runBlocking {
        var native = true
        val scenario = RebuildScenario(model) { contextProvider(facts).runContextAsSystem(native) }
        val thread = scenario.runtime.startThread(ThreadOptions(model = ModelRef("native", "one")))
        thread.run("one")
        scenario.reopen()
        scenario.runtime.resumeThread(thread.id).run("two")
        native = false
        scenario.reopen()
        val other = scenario.runtime.resumeThread(thread.id, ThreadOptions(model = ModelRef("generic", "two")))
        other.run("three")
        facts.day = "Wednesday"
        other.run("four")
        assertEquals(listOf(1, 1, 1, 2), model.sent.map { it.snapshots().size })
        assertEquals(listOf("system", "user"), model.sent.last().snapshots().map { it.role })
        assertTrue("Wednesday" in model.sent.last().snapshots().last().content)
        assertEquals("generic", model.sent.last().modelRef?.providerId)
        assertTrue(model.sent.all { "host_context_data" !in it.system.orEmpty() })
        scenario.check(thread.id)
    }

    @Test fun aUserCopyCannotMasqueradeAsATrimmedRuntimeSnapshot() = runBlocking {
        val scenario = RebuildScenario(model) { contextProvider(facts).historyLimit(1024) }
        val thread = scenario.runtime.startThread()
        thread.run("one".repeat(1000))
        val original = model.sent.first().snapshots().single()
        thread.run("two")
        // The first run is trimmed. Even a byte-identical INPUT is not the runtime's snapshot.
        thread.run(original.content)
        assertEquals(2, model.sent.last().messages.count { it == original })
        scenario.check(thread.id)
    }

    @Test fun aCheckpointBeforeTheNextTurnReinstatesUnchangedFacts() = runBlocking {
        checkCompaction(beforeRun = true)
    }

    @Test fun beforeRunCompactionRestoresBothHostFactsAndThePersistedChecklist() = runBlocking {
        val todo = """{"todos":[{"content":"Verify the booking","status":"in_progress"}]}"""
        val recording = RecordingModel { index, request ->
            when {
                index == 0 -> emitAll(ModelEvent.ToolCall("plan", "update_todo", todo), ModelEvent.Completed)
                index == 1 -> emitAll(ModelEvent.UsageDelta(inputTokens = 800),
                    ModelEvent.ToolCall("pause", "finish", """{"response":"Plan recorded."}"""), ModelEvent.Completed)
                request.messages.last().content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("Planning."), ModelEvent.Completed)
                else -> emitAll(finish("Done."), ModelEvent.Completed)
            }
        }
        val workspace = Files.createTempDirectory("checkpoint-todos-").toFile()
        val scenario = RebuildScenario(recording) {
            workspaceRoot(workspace).contextProvider(facts).limits(LoopLimits(contextWindowTokens = 1000, compactionThresholdRatio = 0.5))
        }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("booking ".repeat(2000)).status)
        scenario.reopen()
        assertEquals(TurnStatus.COMPLETED, scenario.runtime.resumeThread(thread.id).run("continue").status)
        val next = recording.sent.last()
        assertTrue(next.messages.first().content.contains("Planning."))
        assertEquals(recording.sent.first().snapshots(), next.snapshots())
        val reminder = next.messages.single { it.content.startsWith("Runtime todo reminder (after-compaction)") }
        assertTrue(reminder.content.contains("Verify the booking"))
        scenario.check(thread.id)
    }

    @Test fun aCheckpointBetweenToolRoundsReinstatesFactsWithoutCallingProvidersAgain() = runBlocking {
        checkCompaction(beforeRun = false)
    }

    private suspend fun checkCompaction(beforeRun: Boolean) {
        var turns = 0
        val recording = RecordingModel { _, request ->
            when {
                request.messages.last().content == CONVERSATION_COMPACTION_INSTRUCTION_V2 ->
                    emitAll(ModelEvent.TextDelta("A brief summary."), ModelEvent.Completed)
                turns++ == 0 -> emitAll(ModelEvent.UsageDelta(inputTokens = if (beforeRun) 800 else 100), finish("First."), ModelEvent.Completed)
                !beforeRun && turns == 2 -> emitAll(
                    ModelEvent.UsageDelta(inputTokens = 800),
                    ModelEvent.ToolCall("search", "search_tools", """{"query":"calendar"}"""), ModelEvent.Completed,
                )
                else -> emitAll(finish("Done."), ModelEvent.Completed)
            }
        }
        var native = true
        val scenario = RebuildScenario(recording) {
            contextProvider(facts).runContextAsSystem(native).limits(LoopLimits(contextWindowTokens = 1000, compactionThresholdRatio = 0.5))
        }
        val thread = scenario.runtime.startThread()
        assertEquals(TurnStatus.COMPLETED, thread.run("old material ".repeat(2000)).status)
        native = false
        scenario.reopen()
        val resumed = scenario.runtime.resumeThread(thread.id)
        assertEquals(TurnStatus.COMPLETED, resumed.run("continue").status)
        assertEquals(2, facts.calls)
        assertEquals(1, scenario.purposes(thread.id).count { it == RequestPurpose.COMPACTION })
        assertTrue(recording.sent.last().messages.any { "A brief summary." in it.content })
        val original = recording.sent.first().snapshots().single()
        assertEquals("system", original.role)
        assertEquals(original.copy(role = "user"), recording.sent.last().snapshots().single())
        assertEquals(2, scenario.log(thread.id).all().count {
            it.recordType == RecordType.MESSAGE && "host_context_data" in it.data.toString()
        })
        scenario.check(thread.id)
    }

    private fun ModelRequest.snapshots() = messages.filter {
        it.content.startsWith(RUN_CONTEXT_HEADER) && "host_context_data" in it.content
    }

    private class Facts : RuntimeContextProvider {
        override val id = "facts"
        var calls = 0
        var day: String? = "Monday"
        var memory: String? = "likes coffee"

        override suspend fun provide(request: RuntimeContextRequest): RuntimeContextContribution {
            calls++
            val blocks = listOfNotNull(
                memory?.let { block("profile", "user_memory", it, ContextStability.STABLE) },
                day?.let { block("calendar", "today", it, ContextStability.LIVE) },
            )
            // Deliberately unreliable provider digests. Only the rendered facts should drive updates.
            return RuntimeContextContribution(id, blocks, "call-$calls")
        }

        private fun block(id: String, key: String, value: String, stability: ContextStability) = RuntimeContextBlock(
            id, stability, listOf(RuntimeContextDatum(key, RuntimeContextDatumKind.FACT, "self", key, RuntimeContextScalar.Text(value))),
            payloadDigest = "constant",
        )
    }
}
