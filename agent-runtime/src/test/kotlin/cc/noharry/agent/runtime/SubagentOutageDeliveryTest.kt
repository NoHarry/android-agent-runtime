@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.LogErrorCodes
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * U2: inside a real parent turn, `wait_agent` (tool call `wait-1`) meets a parent log that cannot commit. Nothing is
 * handed to the model then: the turn ends with `STORAGE_FAILED` without waiting out the call's timeout. Once the log is
 * written again the host receives each result in exactly one report, under the key it has again after a restart, the
 * model sees no result before that report, and `snapshot().delivered` never turns from true to false.
 */
class SubagentOutageDeliveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun resultsAWaitCouldNotRecordDuringAnOutageAreReportedOnceAfterItHeals() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val kids = listOf("parent-sub-1", "parent-sub-2")
        val storage = OutageStorage()
        val model = OutageScript(listOf(spawnStep(0), spawnStep(1), waitStep(30)))
        val rig = OutageRig(root, ws, storage, model)
        val watch = DeliveredWatch(rig.subagents)
        val liveKey: String
        try {
            val turn = rig.startWaitingTurn(this)
            storage.outage = true
            val waited = System.nanoTime()
            kids.forEach { rig.gate(it).complete(Unit) }
            val result = withTimeout(90_000) { turn.await() }.getOrThrow()
            val heldMillis = (System.nanoTime() - waited) / 1_000_000
            assertEquals(TurnStatus.FAILED, result.status)
            assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
            assertTrue("wait_agent must not hold the turn for its 30 s timeout (held ${heldMillis} ms)", heldMillis < 15_000)
            assertEquals("no model request carried a result", 0, sightings(model.requests, kids))
            watch.start()
            delay(500)
            storage.outage = false
            liveKey = awaitSingleReport(rig, kids)
            watch.stopAndAssertNeverFlipped()
            assertEachSettledOnceWithoutOrphanClaims(root, kids)
        } finally {
            watch.stop()
            storage.outage = false
            rig.close()
        }
        assertRestartReportsAgainUnderTheSameKey(root, ws, kids, liveKey)
    }

    @Test fun aClaimWhoseToolResultCouldNotCommitIsReportedOnceAfterTheLogHeals() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val kids = listOf("parent-sub-1")
        val storage = OutageStorage()
        val model = OutageScript(listOf(spawnStep(0), waitStep(30)))
        val rig = OutageRig(root, ws, storage, model)
        val watch = DeliveredWatch(rig.subagents)
        val liveKey: String
        try {
            storage.beforeCommit = { batch -> if (batch.rows.any { it.type == "tool.result" && "wait-1" in it.data }) storage.outage = true }
            val turn = rig.startWaitingTurn(this)
            kids.forEach { rig.gate(it).complete(Unit) }
            val result = withTimeout(90_000) { turn.await() }.getOrThrow()
            assertEquals(TurnStatus.FAILED, result.status)
            assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
            assertNotNull("the wait's claim was committed before its tool.result failed", claimSpan(root, "wait-1"))
            assertEquals("no model request carried the result", 0, sightings(model.requests, kids))
            watch.start()
            delay(500)
            storage.outage = false
            liveKey = awaitSingleReport(rig, kids)
            watch.stopAndAssertNeverFlipped()
            assertEachSettledOnceWithoutOrphanClaims(root, kids)
        } finally {
            watch.stop()
            storage.outage = false
            rig.close()
        }
        assertRestartReportsAgainUnderTheSameKey(root, ws, kids, liveKey)
    }

    @Test fun aConversationClosedDuringAnOutageIsNeverReportedAndItsDiscardLandsOnceTheLogHeals() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val kid = "parent-sub-1"
        val storage = OutageStorage()
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), waitStep(30))))
        try {
            val turn = rig.startWaitingTurn(this)
            storage.outage = true
            rig.gate(kid).complete(Unit)
            val result = withTimeout(90_000) { turn.await() }.getOrThrow()
            assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
            withContext(Dispatchers.IO) { rig.subagents.cancelSession("parent") }
            delay(500)
            storage.outage = false
            withTimeoutOrNull(20_000) { while (discards(root, kid) == 0 && rig.reports.isEmpty()) delay(50) }
            delay(1_000)
            assertTrue("a child of a conversation the host closed is never reported: ${rig.reports}", rig.reports.isEmpty())
            assertEquals("its DISCARD is written once the log takes writes again", 1, discards(root, kid))
            assertEachSettledOnceWithoutOrphanClaims(root, listOf(kid))
        } finally {
            storage.outage = false
            rig.close()
        }
        val again = OutageRig(root, ws, OutageStorage(), OutageScript(emptyList()), relaunch = false)
        try {
            delay(800)
            assertTrue("nor after a restart: ${again.reports}", again.reports.isEmpty())
            assertTrue(again.subagents.snapshot("parent").single { it.status.sessionId == kid }.delivered)
        } finally {
            again.close()
        }
    }

    @Test fun aSettledChildsDiscardTheLogCouldNotTakeLandsOnceItHeals() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val kid = "parent-sub-1"
        val storage = OutageStorage()
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0))))
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            assertEquals(TurnStatus.COMPLETED, withTimeout(60_000) { rig.rt.resumeThread("parent").run("go") }.status)
            // The child settles, written, after its run ended: the host hears of it once.
            rig.gate(kid).complete(Unit)
            withTimeout(15_000) { while (rig.reports.isEmpty()) delay(50) }
            storage.outage = true
            withContext(Dispatchers.IO) { rig.subagents.cancelSession("parent") }
            delay(500)
            storage.outage = false
            // Only the retried DISCARD can land: the settlement it could ride with is already written.
            withTimeoutOrNull(15_000) { while (discards(root, kid) == 0) delay(50) }
            assertEquals("the DISCARD the host's cancel owed is written once the log heals", 1, discards(root, kid))
        } finally {
            storage.outage = false
            rig.close()
        }
        val again = OutageRig(root, ws, OutageStorage(), OutageScript(emptyList()), relaunch = false)
        try {
            delay(1_000)
            assertTrue("no report after a restart: ${again.reports}", again.reports.isEmpty())
        } finally {
            again.close()
        }
    }

    @Test fun aDeletedConversationsOwedDiscardNeverReachesANewConversationWithItsIds() = runBlocking {
        val root = temp.newFolder()
        val kid = "parent-sub-1"
        val storage = OutageStorage()
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0), waitStep(30), spawnStep(1))))
        try {
            val turn = rig.startWaitingTurn(this)
            storage.outage = true
            rig.gate(kid).complete(Unit)
            assertEquals(LogErrorCodes.STORAGE_FAILED, withTimeout(90_000) { turn.await() }.getOrThrow().error?.code)
            withContext(Dispatchers.IO) { rig.subagents.cancelSession("parent") }
            // Keep the discard owed until the storage writer attempts to mark the parent deleted.
            storage.beforeCommit = { batch ->
                if (batch.deletions.isNotEmpty()) {
                    storage.outage = false
                    storage.beforeCommit = null
                }
            }
            withTimeout(60_000) { withContext(Dispatchers.IO) { rig.rt.deleteThread("parent") } }
            delay(200)
            val again = rig.rt.startThread(ThreadOptions(threadId = "parent"))
            val second = withTimeout(60_000) { again.run("a new conversation with the same id") }
            assertEquals("the new conversation's turn: ${second.error}", TurnStatus.COMPLETED, second.status)
            withTimeoutOrNull(15_000) { while (rig.reports.isEmpty()) delay(50) }
            delay(1_000)
            assertEquals("the new conversation's child is reported once: ${rig.reports}", listOf(listOf(kid)),
                rig.reports.map { report -> report.statuses.map { it.sessionId } })
            assertEquals("no DISCARD lands in the new conversation's log", 0, discardsInCurrentLog(root, kid))
        } finally {
            storage.outage = false
            rig.close()
        }
    }

    @Test fun noHostHookReceivesAResultTheParentsLogCannotRecord() = runBlocking {
        val root = temp.newFolder()
        val kid = "parent-sub-1"
        val storage = OutageStorage()
        val seen = CopyOnWriteArrayList<Pair<String, String>>()
        val hook = object : RuntimeHook {
            override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
                seen += call.toolName to result.resultJson
            }
        }
        val rig = OutageRig(root, temp.newFolder(), storage, OutageScript(listOf(spawnStep(0), waitStep(30))), hook = hook)
        try {
            val turn = rig.startWaitingTurn(this)
            assertTrue("the hook hears the subagent tools: $seen", seen.any { it.first == "spawn_agent" })
            storage.outage = true
            rig.gate(kid).complete(Unit)
            val result = withTimeout(90_000) { turn.await() }.getOrThrow()
            assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
            // A tool's result reaches the host's hooks even when its tool.result cannot be written; wait_agent's must not.
            assertTrue("no hook received the unrecorded result: $seen", seen.none { childAnswer(kid) in it.second })
            storage.outage = false
            awaitSingleReport(rig, listOf(kid))
        } finally {
            storage.outage = false
            rig.close()
        }
        Unit
    }

    @Test fun aResultWhoseToolResultNeverCommitsIsNeverShownDelivered() = runBlocking {
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val kid = "parent-sub-1"
        val storage = OutageStorage()
        val rig = OutageRig(root, ws, storage, OutageScript(listOf(spawnStep(0), waitStep(30))))
        val watch = DeliveredWatch(rig.subagents)
        val lock = java.util.concurrent.atomic.AtomicReference<java.sql.Connection?>()
        try {
            // Another connection takes the write lock right before the wait's tool.result commits: the claim is committed,
            // the receipt is folded in memory and then never committed (SQLITE_BUSY after the busy timeout).
            storage.beforeCommit = { batch ->
                if (lock.get() == null && batch.rows.any { it.type == "tool.result" && "wait-1" in it.data }) {
                    lock.set(DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").also { c ->
                        c.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
                    })
                }
            }
            val turn = rig.startWaitingTurn(this)
            watch.start()
            rig.gate(kid).complete(Unit)
            val result = withTimeout(90_000) { turn.await() }.getOrThrow()
            assertEquals("the turn fails with STORAGE_FAILED: ${result.error}", LogErrorCodes.STORAGE_FAILED, result.error?.code)
            assertNotNull("the wait's claim committed before its tool.result", claimSpan(root, "wait-1"))
            delay(500)
            lock.getAndSet(null)?.let { c -> runCatching { c.createStatement().use { it.execute("COMMIT") } }; c.close() }
            awaitSingleReport(rig, listOf(kid))
            watch.stopAndAssertNeverFlipped()
            assertTrue("a result whose tool.result never committed is never shown delivered: ${watch.everDelivered}", watch.everDelivered.isEmpty())
        } finally {
            watch.stop()
            lock.getAndSet(null)?.let { c -> runCatching { c.createStatement().use { it.execute("COMMIT") } }; c.close() }
            rig.close()
        }
    }

    /** The `subagent.delivered` DISCARD rows naming [kid]. */
    private fun discards(root: File, kid: String): Int = withDatabase(root) { c ->
        c.prepareStatement("SELECT count(*) FROM records WHERE type = 'subagent.delivered' AND data LIKE ? AND data LIKE '%DISCARD%'").use { st ->
            st.setString(1, "%\"$kid\"%")
            st.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    /** Waits for the host's report of [kids] and checks it was the only one: their results, once. Its key. */
    /** The DISCARDs naming [kid] in the current log of thread `parent`. */
    private fun discardsInCurrentLog(root: File, kid: String): Int = withDatabase(root) { c ->
        val log = c.prepareStatement("SELECT log FROM logs WHERE thread = 'parent'").use { st -> st.executeQuery().use { it.next(); it.getLong(1) } }
        c.prepareStatement("SELECT count(*) FROM records WHERE id BETWEEN ? AND ? AND type = 'subagent.delivered' AND data LIKE ? AND data LIKE '%DISCARD%'").use { st ->
            st.setLong(1, LogSchema.recordId(log, 0))
            st.setLong(2, LogSchema.recordId(log, LogSchema.MAX_SEQ))
            st.setString(3, "%\"$kid\"%")
            st.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    private suspend fun awaitSingleReport(rig: OutageRig, kids: List<String>): String {
        withTimeoutOrNull(20_000) { while (rig.reports.flatMap { it.statuses }.size < kids.size) delay(50) }
        delay(1_000)
        assertEquals("one live report once the log is written again: ${rig.reports}", 1, rig.reports.size)
        val report = rig.reports.single()
        assertEquals(kids.toSet(), report.statuses.map { it.sessionId }.toSet())
        report.statuses.forEach { assertEquals(childAnswer(it.sessionId), it.result) }
        return rig.reportKeys.single()
    }

    /** A restart reports the results again (the host never acknowledged them) under the same key; the model saw none. */
    private suspend fun assertRestartReportsAgainUnderTheSameKey(root: File, ws: File, kids: List<String>, liveKey: String) {
        val follow = OutageScript(emptyList())
        val again = OutageRig(root, ws, OutageStorage(), follow, relaunch = false)
        try {
            withTimeoutOrNull(10_000) { while (again.reports.isEmpty()) delay(20) }
            delay(300)
            assertEquals("the restored report keeps the live report's key", listOf(liveKey), again.reportKeys.distinct())
            assertTrue(again.subagents.snapshot("parent").filter { it.status.sessionId in kids }.none { it.delivered })
            withTimeout(30_000) { again.rt.resumeThread("parent").run("follow") }
            assertEquals("the model has seen no result before its report", 0, sightings(follow.requests.take(1), kids))
        } finally {
            again.close()
        }
    }

    private fun sightings(requests: List<ModelRequest>, kids: List<String>): Int =
        requests.sumOf { request -> kids.sumOf { kid -> request.messages.sumOf { occurrences(it.content, childAnswer(kid)) } } }

    private fun occurrences(text: String, needle: String): Int = text.windowed(needle.length).count { it == needle }

    /** The span of the `subagent.delivered` claim of call [callId]; null when there is none. */
    private fun claimSpan(root: File, callId: String): String? = withDatabase(root) { c ->
        c.prepareStatement("SELECT span FROM records WHERE type = 'subagent.delivered' AND data LIKE ?").use { st ->
            st.setString(1, "%\"$callId\"%")
            st.executeQuery().use { if (it.next()) it.getString(1) ?: "<none>" else null }
        }
    }

    /** One `subagent.settled` per child, and no `WAIT_AGENT` claim outside a span (one no `tool.result` can confirm). */
    private fun assertEachSettledOnceWithoutOrphanClaims(root: File, kids: List<String>) = withDatabase(root) { c ->
        kids.forEach { kid ->
            val settled = c.prepareStatement("SELECT count(*) FROM records WHERE type = 'subagent.settled' AND data LIKE ?").use { st ->
                st.setString(1, "%\"$kid\"%")
                st.executeQuery().use { it.next(); it.getInt(1) }
            }
            assertEquals("settled rows of $kid", 1, settled)
        }
        c.createStatement().use { st ->
            st.executeQuery("SELECT data FROM records WHERE type = 'subagent.delivered' AND span IS NULL").use { rows ->
                while (rows.next()) assertTrue("a wait claim outside any span: ${rows.getString(1)}", "WAIT_AGENT" !in rows.getString(1))
            }
        }
    }

    private fun <T> withDatabase(root: File, block: (java.sql.Connection) -> T): T =
        DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).path}").use(block)

    /** Samples `snapshot("parent")` every 20 ms; a child seen delivered and then not is a flip. */
    private class DeliveredWatch(private val subagents: Subagents) {
        private val stop = AtomicBoolean(false)
        private val seenDelivered = ConcurrentHashMap.newKeySet<String>()

        /** The children ever shown delivered. */
        val everDelivered: Set<String> get() = seenDelivered
        private val flips = CopyOnWriteArrayList<String>()
        private var thread: Thread? = null

        fun start() {
            thread = Thread {
                while (!stop.get()) {
                    runCatching { subagents.snapshot("parent") }.getOrNull()?.forEach { item ->
                        val id = item.status.sessionId
                        if (item.delivered) seenDelivered += id else if (id in seenDelivered) flips += id
                    }
                    Thread.sleep(20)
                }
            }.apply { isDaemon = true; start() }
        }

        fun stop() {
            stop.set(true)
            thread?.join(10_000)
        }

        fun stopAndAssertNeverFlipped() {
            stop()
            assertTrue("snapshot().delivered turned from true to false for $flips", flips.isEmpty())
        }
    }
}
