@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.TranscriptProjection
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.RowCursor
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Q9: a follower of the host stream alone reads no conversation, and a follower of every log reads the stored
 * conversations once the list was filled, the open one first, so a start's first rows do not wait on it.
 */
class PluginFollowFirstPassTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Every log read (records or snapshots) of a conversation, by thread id; the host stream's are not counted. */
    private val reads = ConcurrentHashMap<String, AtomicInteger>()

    private inner class Counting(private val real: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by real {
        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                private fun count(log: Long) {
                    storage.logs().firstOrNull { it.log == log }?.thread?.takeIf { it.isNotEmpty() }
                        ?.let { reads.getOrPut(it) { AtomicInteger() }.incrementAndGet() }
                }

                override fun records(log: Long, from: Long, to: Long): RowCursor { count(log); return storage.records(log, from, to) }
                override fun snapshots(log: Long): List<SnapshotRow> { count(log); return storage.snapshots(log) }
            }
        }
    }

    private fun store(root: File) = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).storageDriver(Counting()).buildStore() })

    /** [count] conversations, each with one of this plugin's facts, and one on the host stream; then the store closed. */
    private suspend fun seeded(root: File, count: Int): List<String> {
        val store = store(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facts = ServerPluginFacts("notes", scope) { store }
        try {
            facts.append(null, "kept", body("host"))
            return (0 until count).map { "conv-$it".also { id -> facts.append(id, "kept", body(id)) } }
        } finally { facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun aHostFollowerReadsNoConversationAtAStartOrAtAChange() = runBlocking {
        val root = temporary.newFolder()
        val ids = seeded(root, 20)
        val store = store(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facts = ServerPluginFacts("notes", scope) { store }
        val host = CompletableDeferred<Int>()
        val latest = AtomicInteger(-1)
        reads.clear()
        val handle = facts.projection(Counter()).followHost { count -> latest.set(count); host.complete(count) }
        try {
            assertEquals("the host stream's state at once", 1, withTimeout(10_000) { host.await() })
            facts.append(ids[3], "kept", body("a change in a conversation"))
            facts.append(null, "kept", body("a change on the host"))
            withTimeout(10_000) { while (latest.get() != 2) delay(10) }
            delay(300)
            assertEquals("no conversation read for a host follower: $reads", 0, reads.filterKeys { it != ids[3] }.values.sumOf { it.get() })
        } finally { handle.close(); facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun theStoredConversationsAreReadOnceTheListFilledTheOpenOneFirst() = runBlocking {
        val root = temporary.newFolder()
        val ids = seeded(root, 6)
        val store = store(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val filled = CompletableDeferred<Unit>()
        val facts = ServerPluginFacts("notes", scope, listFilled = { filled.await() }, openThread = { ids[5] }) { store }
        val seen = ConcurrentHashMap<String, Int>()
        val handle = facts.projection(Counter()).follow { id, count -> seen[id ?: "host"] = count }
        try {
            withTimeout(10_000) { while (!seen.containsKey("host") || !seen.containsKey(ids[5])) delay(10) }
            facts.append(ids[2], "kept", body("a change while the list fills"))
            withTimeout(10_000) { while (seen[ids[2]] != 2) delay(10) }
            delay(300)
            assertEquals("before the list filled: the host, the open one and the changed one only",
                setOf("host", ids[5], ids[2]), seen.keys.toSet())
            filled.complete(Unit)
            withTimeout(10_000) { while (!seen.keys.containsAll(ids)) delay(10) }
            assertTrue(ids.all { (seen[it] ?: 0) >= 1 })
        } finally { handle.close(); facts.close(); scope.coroutineContext.job.cancelAndJoin(); store.closeAndJoin() }
    }

    @Test fun liveUpdatesOvertakeHistoryEvenWhileThePreviousLogIsBeingEvicted() {
        val reads = PendingFactReads()
        repeat(500) { reads.add("th-$it", firstPass = true) }
        assertEquals("th-0" to true, reads.next(allowHistory = true))
        reads.add("th-499", firstPass = false)
        reads.add("th-499", firstPass = true)
        reads.add("active", firstPass = false)
        assertEquals("th-499" to false, reads.next(allowHistory = false))
        assertEquals("active" to false, reads.next(allowHistory = false))
        assertEquals(null, reads.next(allowHistory = false))
        assertEquals("th-1" to true, reads.next(allowHistory = true))
    }

    @Test fun blockedListenerDoesNotHoldUpAnotherPlugin() = runBlocking {
        val root = temporary.newFolder()
        val ids = seeded(root, 12)
        val store = store(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val slow = ServerPluginFacts("notes", scope) { store }
        val fast = ServerPluginFacts("other", scope) { store }
        val first = CompletableDeferred<String>()
        val gate = CountDownLatch(1)
        val fastSeen = CompletableDeferred<Unit>()
        try {
            slow.projection(Counter()).follow { id, _ ->
                if (id != null && first.complete(id)) check(gate.await(15, TimeUnit.SECONDS))
            }
            val blocked = withTimeout(5_000) { first.await() }
            fast.projection(Counter()).follow { id, _ -> if (id != null && id != blocked) fastSeen.complete(Unit) }
            withTimeout(5_000) { fastSeen.await() }
            assertTrue(blocked in ids)
        } finally {
            gate.countDown()
            slow.close()
            fast.close()
            scope.coroutineContext.job.cancelAndJoin()
            store.closeAndJoin()
        }
    }

    @Test fun aColdReadQueuesOnlyOtherColdLoadsOfTheSameStore() = runBlocking {
        val first = store(temporary.newFolder())
        val other = store(temporary.newFolder())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val blocked = async { first.coldRead { entered.complete(Unit); release.await() } }
            entered.await()
            val queued = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { first.coldRead { 2 } }
            assertTrue(queued.isActive)
            assertEquals(3, withTimeout(5_000) { other.coldRead { 3 } })
            withTimeout(5_000) { first.open() }
            release.complete(Unit)
            blocked.await()
            assertEquals(2, queued.await())
        } finally { release.complete(Unit); first.closeAndJoin(); other.closeAndJoin() }
    }

    @Test fun theFirstPassReleasesIdleLogsAndKeepsTheOpenAndRunningOnes() = runBlocking {
        val root = temporary.newFolder()
        val ids = seeded(root, 8)
        val (open, running, watched, idle) = ids
        val store = store(root)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val filled = CompletableDeferred<Unit>()
        val runner = AgentRuntimeBuilder.create().storage(root).model(gatedModel(entered, finish)).build()
        val run = async(Dispatchers.IO) { runner.resumeThread(running).run(TurnInput.text("input")) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val facts = listOf("notes", "plans", "cards").map {
            ServerPluginFacts(it, scope, listFilled = { filled.await() }, openThread = { open }) { store }
        }
        val seen = facts.map { ConcurrentHashMap<String, Int>() }
        val handles = facts.zip(seen).map { (plugin, counts) ->
            plugin.projection(Counter()).follow { id, count -> counts[id ?: "host"] = count }
        }
        var subscription: AutoCloseable? = null
        try {
            subscription = store.subscribe(watched) {}
            withTimeout(10_000) {
                entered.await()
                filled.complete(Unit)
                while (seen.any { !it.keys.containsAll(ids) }) delay(10)
            }
            val kept = listOf(open, running, watched)
            withTimeoutOrNull(5_000) { while (ids.filter(store::isLoaded) != kept) delay(20) }
            assertEquals("the open log, active span and per-log listener keep their logs loaded", kept, ids.filter(store::isLoaded))
            assertEquals(1, seen.first()[idle])
            facts.first().append(idle, "kept", body("after eviction"))
            withTimeout(10_000) { while (seen.first()[idle] != 2) delay(10) }
            finish.complete(Unit)
            assertEquals(TurnStatus.COMPLETED, withTimeout(10_000) { run.await() }.status)
        } finally {
            finish.complete(Unit)
            handles.forEach(AutoCloseable::close)
            facts.forEach(AutoCloseable::close)
            subscription?.close()
            withContext(NonCancellable) {
                scope.coroutineContext.job.cancelAndJoin()
                runner.closeAndJoin()
                store.closeAndJoin()
            }
        }
    }

    @Test fun aBlobCanBeNamedAfterAFirstPassWhileItWasCommitting() = runBlocking {
        val root = temporary.newFolder()
        val id = "photo-thread"
        seedForBlobCommit(root, id)
        val gate = BlobCommitGate()
        val store = transcriptStore(root, gate)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val seen = CompletableDeferred<Int>()
        val retrying = CompletableDeferred<Unit>()
        val releaseChecks = AtomicInteger()
        val notes = ServerPluginFacts("notes", scope, openThread = {
            // Allow the first release attempt. On a retry, keep the log for the read below.
            if (seen.isCompleted && releaseChecks.incrementAndGet() > 1) {
                retrying.complete(Unit)
                id
            } else null
        }) { store }
        val photos = ServerPluginFacts("photos", scope) { store }
        var follow: AutoCloseable? = null
        try {
            val view = notes.projection(Counter())
            assertEquals(1, store.readOrNull(id, TranscriptProjection)?.turns?.size)
            val bytes = ByteArray(256 * 1024) { it.toByte() }
            val sha = photos.putBlob(id, bytes, "image/jpeg")
            assertTrue("the blob commit is in flight", withContext(Dispatchers.IO) { gate.entered.await(10, TimeUnit.SECONDS) })
            follow = view.follow { thread, count -> if (thread == id) seen.complete(count) }
            withTimeout(10_000) {
                assertEquals(1, seen.await())
                while (store.isLoaded(id) && !retrying.isCompleted) delay(10)
            }
            assertEquals(1, store.readOrNull(id, TranscriptProjection)?.turns?.size)
            gate.release.countDown()
            val committed = photos.append(id, "checkpoint", body("after the blob commit"))
            assertArrayEquals(bytes, photos.readBlob(id, sha))
            val photo = photos.append(id, "photo", buildJsonObject { put("blob", sha) })
            assertTrue(photo > committed)
        } finally {
            gate.release.countDown()
            follow?.close()
            notes.close()
            photos.close()
            scope.coroutineContext.job.cancelAndJoin()
            store.closeAndJoin()
        }
    }

    private fun transcriptStore(root: File, driver: LogStorageFactory = JdbcLogStorage.Factory()) =
        AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).storageDriver(driver).projection(TranscriptProjection).buildStore()
        })

    /** Persist the core and follower projections so their first reads add no snapshots during the blob commit. */
    private suspend fun seedForBlobCommit(root: File, id: String) {
        val store = transcriptStore(root)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val notes = ServerPluginFacts("notes", scope) { store }
        try {
            notes.append(id, "kept", body("seed"))
            store.record(id, RecordedTurn("question", "answer", "chat"))
            assertEquals(1, notes.projection(Counter()).thread(id))
        } finally {
            notes.close()
            scope.coroutineContext.job.cancelAndJoin()
            store.closeAndJoin()
        }
    }

    private class BlobCommitGate(private val real: LogStorageFactory = JdbcLogStorage.Factory()) : LogStorageFactory by real {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
            val storage = real.open(database, readOnly, init)
            return object : LogStorage by storage {
                override fun commit(batch: CommitBatch) {
                    if (batch.blobs.isNotEmpty()) {
                        entered.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                    }
                    storage.commit(batch)
                }
            }
        }
    }

    private fun gatedModel(entered: CompletableDeferred<Unit>, finish: CompletableDeferred<Unit>) = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flow {
            entered.complete(Unit)
            finish.await()
            emit(ModelEvent.ToolCall("fin", "finish", """{"response":"ok","outcome":"success"}"""))
            emit(ModelEvent.Completed)
        }
    }

    private fun body(text: String) = buildJsonObject { put("text", text) }

    private class Counter : LogProjection<Int> {
        override val id = "counter"
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, event: SessionEvent) =
            if ((event.payload as? SessionEventPayload.Fact)?.kind == "kept") state + 1 else state
        override fun encode(state: Int) = state.toString()
        override fun decode(text: String) = text.toInt()
    }
}
