@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.*
import cc.noharry.agent.runtime.log.projections.SubagentsProjection
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for C3/M2 (unwritable parent settle under real storage conditions),
 * S6 (two Subagents on one root + deterministic collision retry), and S7 (per-parent spawn lock).
 */
class SubagentSettleAndConcurrencyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun m2_realCorruptParentUntilRestartPreservesOneAndTwoChildrenWithoutCrashing() = runBlocking {
        for (count in listOf(1, 2)) {
            val uncaught = CopyOnWriteArrayList<Throwable>()
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
            val root = temp.newFolder()
            val ws = temp.newFolder()
            val gates = (1..count).associate { "parent-sub-$it" to CompletableDeferred<Unit>() }
            val started = CopyOnWriteArrayList<String>()
            val subagents = Subagents(launcher = SubagentLauncher { spec ->
                flow {
                    started += spec.sessionId
                    gates.getValue(spec.sessionId).await()
                    emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "answer of ${spec.sessionId}", emptyList())))
                }
            })
            val rt = runtime(root, subagents, ws) as DefaultThreadRuntime
            val kids: List<String>
            try {
                rt.startThread(ThreadOptions(threadId = "parent"))
                kids = (1..count).map { "parent-" + spawn(subagents, "parent", "run-1") }
                subagents.runEnded("run-1")
                withTimeout(5_000) { while (started.size < count) delay(10) }
                // Inject a real corrupt record into parent log in SQLite.
                val parent = rt.logs.logs.open("parent")!!
                parent.flushBlocking()
                val badId = LogSchema.recordId(parent.logId, parent.lastSeq + 1)
                DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { c ->
                    c.createStatement().use { it.executeUpdate("INSERT INTO records(id,t,type,ign,data) VALUES ($badId,1,'fact',0,'{not json')") }
                }
                parent.lock.lock()
                try { parent.loaded = null } finally { parent.lock.unlock() }
                assertEquals(LogErrorCodes.LOG_CORRUPT, rt.diagnostics.logStatus("parent").code)

                kids.forEach { gates.getValue(it).complete(Unit) }
                withTimeout(10_000) {
                    while (subagents.snapshot("parent").count { it.status.sessionId in kids && it.status.state.finished } < count) delay(20)
                }
                val live = subagents.snapshot("parent").filter { it.status.sessionId in kids }
                kids.forEach { kid ->
                    val status = live.single { it.status.sessionId == kid }.status
                    assertEquals(SubagentState.COMPLETED, status.state)
                    assertEquals("answer of $kid", status.result)
                }
            } finally {
                subagents.closeAndJoin()
                rt.closeAndJoin()
                Thread.setDefaultUncaughtExceptionHandler(previous)
            }
            // Repair the bad SQLite row and restart: child logs are durable so recovery must persist all outcomes.
            DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { c ->
                c.createStatement().use { it.executeUpdate("DELETE FROM records WHERE data='{not json'") }
            }
            val reports = CopyOnWriteArrayList<SubagentReport>()
            val afterSubagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch") })
            afterSubagents.onReport { reports += it }
            val afterRt = runtime(root, afterSubagents, ws) as DefaultThreadRuntime
            try {
                withTimeout(5_000) {
                    while (reports.flatMap { it.statuses }.map { it.sessionId }.toSet() != kids.toSet()) delay(20)
                }
                val snaps = afterSubagents.snapshot("parent").filter { it.status.sessionId in kids }
                kids.forEach { kid ->
                    assertEquals("answer of $kid", snaps.single { it.status.sessionId == kid }.status.result)
                    assertEquals("answer of $kid", afterRt.logs.logs.open("parent")!!.read(SubagentsProjection) { it.children[kid]?.settled?.result })
                }
                assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
            } finally {
                afterSubagents.closeAndJoin()
                afterRt.closeAndJoin()
            }
        }
    }

    @Test fun m2_realExternalExclusiveLockBlocksThenRetriesAndPersistsOnUnlock() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            flow {
                started.complete(Unit)
                gate.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "locked answer ${spec.sessionId}", emptyList())))
            }
        })
        val rt = runtime(root, subagents, ws) as DefaultThreadRuntime
        var conn: java.sql.Connection? = null
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            val kid = "parent-" + spawn(subagents, "parent", "run-1")
            subagents.runEnded("run-1")
            started.await()
            rt.logs.logs.open("parent")!!.flushBlocking()
            conn = DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}")
            conn.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            gate.complete(Unit)
            // Wait until settle finishes attempting against the locked DB.
            withTimeout(25_000) {
                while (subagents.snapshot("parent").none { it.status.sessionId == kid && it.status.state.finished }) delay(50)
            }
            // R3 / C3: snapshot() must NEVER block on storage retries while DB is locked, must NOT flip terminal
            // state to FAILED, and must retain the child's result in memory for the live parent.
            val snapStart = System.nanoTime()
            val whileLocked = subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            val snapMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - snapStart)
            assertTrue("snapshot() while DB locked must be non-blocking (< 500ms, was ${snapMs}ms)", snapMs < 500)
            assertEquals("Successful child must not flip to FAILED while locked", SubagentState.COMPLETED, whileLocked.state)
            assertEquals("locked answer $kid", whileLocked.result)

            conn.createStatement().use { it.execute("COMMIT") }
            conn.close()
            conn = null

            // Background watchdog retries asynchronously once the lock is released and persists subagent.settled.
            withTimeout(10_000) {
                while (rt.logs.logs.open("parent")?.read(SubagentsProjection) { it.children[kid]?.settled } == null) {
                    subagents.snapshot("parent")
                    delay(25)
                }
            }
            val afterUnlock = subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals(SubagentState.COMPLETED, afterUnlock.state)
            assertEquals("locked answer $kid", afterUnlock.result)
            val persisted = rt.logs.logs.open("parent")!!.read(SubagentsProjection) { it.children[kid]?.settled }
            assertEquals("locked answer $kid", persisted?.result)
            assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
        } finally {
            runCatching { conn?.createStatement()?.use { it.execute("ROLLBACK") } }
            runCatching { conn?.close() }
            runCatching { subagents.closeAndJoin() }
            runCatching { rt.closeAndJoin() }
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun m2_closeAndJoinRetriesPendingSettleWhenSpaceReturns() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val full = AtomicBoolean(false)
        val faults = MutableFaults().apply {
            hook = { table, _ -> if (full.get() && table == "records") throw java.io.IOException("database or disk is full") }
        }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            flow {
                started.complete(Unit)
                gate.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "close-retry ${spec.sessionId}", emptyList())))
            }
        }).also { it.onReport { reports += it } }
        val rt = AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws)
            .storageDriver(JdbcDriver.factory(faults)).modelClient(GoldenScriptedModel(emptyList()))
            .subagents(subagents).build() as DefaultThreadRuntime
        val kid: String
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            kid = "parent-" + spawn(subagents, "parent", "run-1")
            subagents.runEnded("run-1")
            started.await()
            rt.logs.logs.open("parent")!!.flushBlocking()
            full.set(true)
            gate.complete(Unit)
            withTimeout(10_000) {
                while (subagents.snapshot("parent").none { it.status.sessionId == kid && it.status.state.finished }) delay(20)
            }
            // R3 / C3 / T2: while full, no host report is emitted while unpersisted; child retains COMPLETED + result in memory.
            assertTrue("Must not emit fake COMPLETED report while unpersisted", reports.isEmpty())
            val live = subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals(SubagentState.COMPLETED, live.state)
            assertEquals("close-retry $kid", live.result)
            // Space returns just before closeAndJoin (no manual retryUnsettled/snapshot call).
            full.set(false)
        } finally {
            subagents.closeAndJoin()
            rt.closeAndJoin()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        // Cold restart: closeAndJoin must have persisted the pending settle before closing logBook.
        val afterSubagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch") })
        val afterRt = runtime(root, afterSubagents, ws) as DefaultThreadRuntime
        try {
            val after = afterSubagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals(SubagentState.COMPLETED, after.state)
            assertEquals("close-retry $kid", after.result)
            assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
        } finally {
            afterSubagents.closeAndJoin()
            afterRt.closeAndJoin()
        }
    }

    @Test fun m2_diskFullUntilCloseSurfacesExplicitStorageFailedLiveAndOnClose() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val full = AtomicBoolean(false)
        val faults = MutableFaults().apply {
            hook = { table, _ -> if (full.get() && table == "records") throw java.io.IOException("database or disk is full") }
        }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        val terminalSeen = CompletableDeferred<SubagentStatus>()
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            flow {
                started.complete(Unit)
                gate.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "unpersisted ${spec.sessionId}", emptyList())))
            }
        }).also {
            it.onReport { r -> reports += r }
            it.onStatus { s -> if (s.state.finished) terminalSeen.complete(s) }
        }
        val rt = AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws)
            .storageDriver(JdbcDriver.factory(faults)).modelClient(GoldenScriptedModel(emptyList()))
            .subagents(subagents).build() as DefaultThreadRuntime
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            val kid = "parent-" + spawn(subagents, "parent", "run-1")
            subagents.runEnded("run-1")
            started.await()
            rt.logs.logs.open("parent")!!.flushBlocking()
            full.set(true)
            gate.complete(Unit)
            val status = withTimeout(10_000) { terminalSeen.await() }
            assertTrue("Must not emit fake COMPLETED report while unpersisted", reports.isEmpty())
            assertEquals(SubagentState.COMPLETED, status.state)
            assertEquals("unpersisted $kid", status.result)
            val snap = subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals(SubagentState.COMPLETED, snap.state)
            assertEquals("unpersisted $kid", snap.result)

            val closeError = runCatching { subagents.closeAndJoin() }.exceptionOrNull()
            assertTrue("closeAndJoin must surface LogFailedException(STORAGE_FAILED), got: $closeError",
                closeError is LogFailedException && closeError.code == LogErrorCodes.STORAGE_FAILED)
            assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
            rt.closeAndJoin()
            full.set(false)

            // Cold restart after unpersisted close must surface FAILED + STORAGE_FAILED (not CANCELLED / PROCESS_ENDED).
            val afterSubagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch") })
            val afterRt = runtime(root, afterSubagents, ws) as DefaultThreadRuntime
            try {
                val after = afterSubagents.snapshot("parent").single { it.status.sessionId == kid }.status
                assertEquals("Restart after unpersisted close must report FAILED", SubagentState.FAILED, after.state)
                assertTrue("Expected STORAGE_FAILED after restart, got: ${after.error}", after.error.startsWith(LogErrorCodes.STORAGE_FAILED))
            } finally {
                afterSubagents.closeAndJoin()
                afterRt.closeAndJoin()
            }
        } finally {
            full.set(false)
            runCatching { rt.closeAndJoin() }
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun r3_exclusiveLockHeldThroughCloseIsNonBlockingLiveAndSurfacesStorageErrorAfterRestart() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val statuses = CopyOnWriteArrayList<SubagentState>()
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            flow {
                started.complete(Unit)
                gate.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "locked-through-close ${spec.sessionId}", emptyList())))
            }
        }).also { it.onStatus { s -> statuses += s.state } }
        val rt = runtime(root, subagents, ws) as DefaultThreadRuntime
        var conn: java.sql.Connection? = null
        val kid: String
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            kid = "parent-" + spawn(subagents, "parent", "run-1")
            subagents.runEnded("run-1")
            started.await()
            rt.logs.logs.open("parent")!!.flushBlocking()
            conn = DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}")
            conn.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            gate.complete(Unit)
            withTimeout(25_000) {
                while (subagents.snapshot("parent").none { it.status.sessionId == kid && it.status.state.finished }) delay(50)
            }
            val snapStart = System.nanoTime()
            val live = subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            val snapMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - snapStart)
            assertTrue("snapshot() while locked must be fast (< 500ms, was ${snapMs}ms)", snapMs < 500)
            assertEquals(SubagentState.COMPLETED, live.state)
            assertEquals("locked-through-close $kid", live.result)
            assertFalse("Terminal state must never flip through FAILED", SubagentState.FAILED in statuses)

            val closeErr = runCatching { subagents.closeAndJoin() }.exceptionOrNull()
            assertTrue("closeAndJoin must surface STORAGE_FAILED, got $closeErr", closeErr is LogFailedException)
            rt.closeAndJoin()
        } finally {
            runCatching { conn?.createStatement()?.use { it.execute("COMMIT") } }
            runCatching { conn?.close() }
            runCatching { rt.closeAndJoin() }
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        val afterSubagents = Subagents(launcher = SubagentLauncher { error("Recovery must not relaunch") })
        val afterRt = runtime(root, afterSubagents, ws) as DefaultThreadRuntime
        try {
            val after = afterSubagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals(SubagentState.FAILED, after.state)
            assertTrue("Expected STORAGE_FAILED after restart, got: ${after.error}", after.error.startsWith(LogErrorCodes.STORAGE_FAILED))
            assertTrue("uncaught: $uncaught", uncaught.isEmpty())
        } finally {
            afterSubagents.closeAndJoin()
            afterRt.closeAndJoin()
        }
    }

    @Test fun m2_realNewerFormatParentDoesNotCrashAndPreservesChildResult() = runBlocking {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        val root = temp.newFolder()
        val ws = temp.newFolder()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val terminalSeen = CompletableDeferred<SubagentStatus>()
        val subagents = Subagents(launcher = SubagentLauncher {
            flow {
                started.complete(Unit)
                gate.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "newer-format answer", emptyList())))
            }
        }).also { it.onStatus { s -> if (s.state.finished) terminalSeen.complete(s) } }
        val rt = runtime(root, subagents, ws) as DefaultThreadRuntime
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            val kid = "parent-" + spawn(subagents, "parent", "run-1")
            started.await()
            val parent = rt.logs.logs.open("parent")!!
            parent.flushBlocking()
            val id = LogSchema.recordId(parent.logId, parent.lastSeq + 1)
            DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").use { conn ->
                conn.createStatement().use { st ->
                    st.executeUpdate("INSERT INTO records(id,t,type,ign,data) VALUES ($id,999,'future.record',0,'{}')")
                }
            }
            parent.lock.lock()
            try { parent.loaded = null } finally { parent.lock.unlock() }
            assertEquals(LogErrorCodes.LOG_NEWER_FORMAT, rt.diagnostics.logStatus("parent").code)

            gate.complete(Unit)
            val status = withTimeout(5_000) { terminalSeen.await() }
            assertEquals(SubagentState.COMPLETED, status.state)
            assertEquals("newer-format answer", status.result)
            // Child log itself is durable on disk.
            val childLog = rt.logs.logs.open(kid)!!
            assertNotNull(childLog.read(cc.noharry.agent.runtime.log.projections.ThreadProjection) { it.lastTurn })
            assertTrue("uncaught exceptions: $uncaught", uncaught.isEmpty())
        } finally {
            subagents.closeAndJoin()
            rt.closeAndJoin()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun s6_twoSubagentsInstancesSharingOneRootNeverCollideUnderConcurrentSpawns() = runBlocking {
        val root = temp.newFolder()
        val a = Subagents(SubagentConfig(maxActivePerSession = 100), launcher = SubagentLauncher { emptyFlow() })
        val b = Subagents(SubagentConfig(maxActivePerSession = 100), launcher = SubagentLauncher { emptyFlow() })
        val ra = runtime(root, a)
        val rb = runtime(root, b)
        try {
            ra.startThread(ThreadOptions(threadId = "parent"))
            val ids = CopyOnWriteArrayList<String>()
            val failures = CopyOnWriteArrayList<String>()
            repeat(40) {
                val gate = CountDownLatch(1)
                val jobs = listOf(a, b).map { svc ->
                    async(Dispatchers.IO) {
                        gate.await()
                        runCatching { spawn(svc, "parent") }
                    }
                }
                gate.countDown()
                jobs.awaitAll().forEach { res ->
                    res.exceptionOrNull()?.let { failures += "${it.javaClass.simpleName}: ${it.message}" }
                    res.getOrNull()?.let { id -> ids += id }
                }
            }
            assertTrue("concurrent spawns across two Subagents must not fail: $failures", failures.isEmpty())
            assertEquals(80, ids.size)
            assertEquals(80, ids.toSet().size)
            assertTrue(ra.diagnostics.logStatus("parent").writable)
            val spawned = ra.diagnostics.querySessionEvents(
                SessionEventQuery("parent", types = setOf(SessionEventType.SUBAGENT_SPAWNED), limit = 1000),
            )
            assertEquals(80, spawned.size)
        } finally {
            ra.closeAndJoin(); rb.closeAndJoin(); a.closeAndJoin(); b.closeAndJoin()
        }
    }

    @Test fun s6_spawnNextRetriesDeterministicallyOnThreadExistsCollision() = runBlocking {
        val root = temp.newFolder()
        val subagents = Subagents(launcher = SubagentLauncher { emptyFlow() })
        val rt = runtime(root, subagents)
        try {
            rt.startThread(ThreadOptions(threadId = "parent"))
            val collided = AtomicBoolean(false)
            subagents.logBookForTest().beforeSpawnCreate = { candidateId ->
                if (candidateId == "parent-sub-1" && collided.compareAndSet(false, true)) {
                    // Race an external creation of parent-sub-1 right before createChild runs.
                    runBlocking { rt.startThread(ThreadOptions(threadId = candidateId)) }
                }
            }
            val allocated = spawn(subagents, "parent")
            assertTrue("Collision hook must have fired", collided.get())
            assertEquals("spawnNext must catch ThreadExistsException and retry to sub-2", "sub-2", allocated)
        } finally {
            subagents.closeAndJoin(); rt.closeAndJoin()
        }
    }

    @Test fun s7_spawnDoesNotHoldSubagentsLockOrBlockOtherParentsAcrossStorageIo() = runBlocking {
        val root = temp.newFolder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val faults = MutableFaults()
        faults.hook = { table, _ ->
            if (table == "records" && armed.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val subagents = Subagents(launcher = SubagentLauncher { emptyFlow() })
        val rt = AgentRuntimeBuilder.create().storage(root).workspaceRoot(temp.newFolder())
            .storageDriver(JdbcDriver.factory(faults)).modelClient(GoldenScriptedModel(emptyList()))
            .subagents(subagents).build()
        try {
            rt.startThread(ThreadOptions(threadId = "parent-a"))
            rt.startThread(ThreadOptions(threadId = "parent-b"))
            armed.set(true)
            val spawningA = async(Dispatchers.IO) { spawn(subagents, "parent-a") }
            assertTrue("spawn for parent-a should reach storage commit", entered.await(5, TimeUnit.SECONDS))
            try {
                // While parent-a spawn is blocked in SQLite commit, non-conflicting Subagents operations AND spawning
                // on a different parent's per-parent lock must not stall on parent-a's spawn lock.
                val quick = withTimeout(1_000) {
                    subagents.onStatus {}
                    subagents.runEnded("unrelated-run")
                    // Acquire parent-b's per-parent spawn lock immediately while parent-a holds its lock.
                    val acquiredOtherParentLock = synchronized((rt as DefaultThreadRuntime).logs.logs.subagentSpawnLock("parent-b")) { true }
                    assertTrue(acquiredOtherParentLock)
                    true
                }
                assertTrue(quick)
            } finally {
                release.countDown()
            }
            assertEquals("sub-1", withTimeout(5_000) { spawningA.await() })
            assertEquals("sub-1", withTimeout(5_000) { spawn(subagents, "parent-b") })
        } finally {
            release.countDown(); rt.closeAndJoin(); subagents.closeAndJoin()
        }
    }

    @Test fun t2_waitAgentDuringOutageDoesNotDoubleDeliverAfterRecoveryOrRestart(): Unit = runBlocking {
        val root = temp.newFolder(); val ws = temp.newFolder()
        val rig = OutageRig(root, ws)
        var conn: java.sql.Connection? = null
        val kid: String
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            kid = "parent-" + spawn(rig.subagents, "parent", "run-1")
            rig.subagents.runEnded("run-1"); rig.awaitStarted(1)
            rig.rt.logs.logs.open("parent")!!.flushBlocking()
            conn = lockExclusive(root)
            rig.complete(kid); rig.awaitFinished("parent", kid)
            val waited = runCatching { rig.subagents.execute("wait_agent", """{"timeout_seconds":0}""", SubagentCall("parent", "run-2", null)) }
            val refused = waited.exceptionOrNull()
            assertTrue("wait_agent must not hand over a result the log cannot record: $waited",
                refused is LogFailedException && refused.code == LogErrorCodes.STORAGE_FAILED)
            unlockExclusive(conn); conn = null
            withTimeout(15_000) {
                while (rig.entry("parent", kid)?.settled == null) { rig.subagents.snapshot("parent"); delay(50) }
            }
            delay(300)
            assertEquals("a wait during the outage handed nothing over: the result stays undelivered", false, rig.entry("parent", kid)?.delivered)
            assertTrue("Must not re-report after recovery: ${rig.reports}", rig.reports.isEmpty())
        } finally {
            conn?.let(::unlockExclusive); rig.close()
        }
        val again = OutageRig(root, ws, relaunch = false)
        try {
            delay(400)
            assertEquals("the undelivered result is reported once after restart: ${again.reports}", 1, again.reports.size)
            assertEquals(false, again.entry("parent", kid)?.delivered)
            assertEquals(1, again.rt.logs.index.list().single { it.id == "parent" }.pendingChildReports)
        } finally { again.close() }
    }

    @Test fun t2_snapshotAndStatusesStayNonBlockingWithTwoChildrenUnderExclusiveLock(): Unit = runBlocking {
        val root = temp.newFolder(); val ws = temp.newFolder()
        val rig = OutageRig(root, ws)
        var conn: java.sql.Connection? = null
        val stop = AtomicBoolean(false)
        val maxMs = java.util.concurrent.atomic.AtomicLong(0L)
        val errors = CopyOnWriteArrayList<Throwable>()
        val sampler = Thread { sampleSnapshots(rig.subagents, stop, maxMs, errors) }.apply { isDaemon = true }
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            val k1 = "parent-" + spawn(rig.subagents, "parent", "run-1")
            val k2 = "parent-" + spawn(rig.subagents, "parent", "run-1")
            rig.subagents.runEnded("run-1"); rig.awaitStarted(2)
            rig.rt.logs.logs.open("parent")!!.flushBlocking()
            conn = lockExclusive(root); sampler.start()
            rig.complete(k1); rig.awaitFinished("parent", k1)
            delay(3_000)
            unlockExclusive(conn); conn = null
            // Prompt persistence on immediate snapshot() after unlock (Audit5M2ProbeTest.d contract).
            rig.subagents.snapshot("parent")
            assertEquals("answer-$k1", rig.entry("parent", k1)?.settled?.result)
            rig.complete(k2); rig.awaitFinished("parent", k2)
        } finally {
            stop.set(true); sampler.join(10_000)
            conn?.let(::unlockExclusive); rig.close()
        }
        assertTrue("Sampler errors: $errors", errors.isEmpty())
        assertTrue("snapshot()/statuses() max latency must stay < 500ms while locked (was ${maxMs.get()}ms)", maxMs.get() < 500L)
    }

    @Test fun t2_preallocatedUnpersistedMarkerSurvivesReadOnlyRootThroughClose(): Unit = runBlocking {
        val root = temp.newFolder(); val ws = temp.newFolder()
        val rig = OutageRig(root, ws)
        var conn: java.sql.Connection? = null
        val kid: String
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            kid = "parent-" + spawn(rig.subagents, "parent", "run-1")
            rig.subagents.runEnded("run-1"); rig.awaitStarted(1)
            rig.rt.logs.logs.open("parent")!!.flushBlocking()
            conn = lockExclusive(root)
            rig.complete(kid); rig.awaitFinished("parent", kid)
            assertTrue("No host report while unpersisted", rig.reports.isEmpty())
            Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
            val closeErr = runCatching { rig.subagents.closeAndJoin() }.exceptionOrNull()
            assertTrue("closeAndJoin must surface STORAGE_FAILED, got $closeErr", closeErr is LogFailedException)
            runCatching { rig.rt.closeAndJoin() }
        } finally {
            Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            conn?.let(::unlockExclusive)
        }
        val again = OutageRig(root, ws, relaunch = false)
        try {
            val after = again.subagents.snapshot("parent").single { it.status.sessionId == kid }.status
            assertEquals("Restart must surface FAILED, not CANCELLED/PROCESS_ENDED", SubagentState.FAILED, after.state)
            assertTrue("Expected STORAGE_FAILED, got: ${after.error}", after.error.startsWith(LogErrorCodes.STORAGE_FAILED))
        } finally { again.close() }
    }

    @Test fun t2_unpersistedChildEmitsSingleStableReportOnlyAfterPersistence(): Unit = runBlocking {
        val root = temp.newFolder(); val ws = temp.newFolder()
        val full = AtomicBoolean(false)
        val faults = MutableFaults().apply {
            hook = { table, _ -> if (full.get() && table == "records") throw java.io.IOException("database or disk is full") }
        }
        val rig = OutageRig(root, ws, faults)
        try {
            rig.rt.startThread(ThreadOptions(threadId = "parent"))
            val kid = "parent-" + spawn(rig.subagents, "parent", "run-1")
            rig.subagents.runEnded("run-1"); rig.awaitStarted(1)
            rig.rt.logs.logs.open("parent")!!.flushBlocking()
            full.set(true); rig.complete(kid); rig.awaitFinished("parent", kid)
            delay(400)
            assertTrue("Must not emit report while unpersisted", rig.reports.isEmpty())
            full.set(false)
            withTimeout(10_000) { while (rig.reports.isEmpty()) { rig.subagents.snapshot("parent"); delay(50) } }
            val report = rig.reports.single()
            val key = rig.subagents.reportKey(report); val turnId = rig.subagents.reportTurnId(report)
            assertFalse("reportKey must bind to settledSeq, not stall fallback: $key", key.contains("stall:"))
            assertEquals(key, rig.subagents.reportKey(report))
            assertEquals(turnId, rig.subagents.reportTurnId(report))
        } finally { full.set(false); rig.close() }
    }

    private fun lockExclusive(root: File) = DriverManager.getConnection("jdbc:sqlite:${File(root, "log.db").path}").also { c ->
        c.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
    }

    private fun unlockExclusive(c: java.sql.Connection) {
        runCatching { c.createStatement().use { it.execute("COMMIT") } }
        runCatching { c.close() }
    }

    private fun sampleSnapshots(
        subagents: Subagents,
        stop: AtomicBoolean,
        maxMs: java.util.concurrent.atomic.AtomicLong,
        errors: CopyOnWriteArrayList<Throwable>,
    ) {
        while (!stop.get()) {
            for (call in listOf<() -> Any?>({ subagents.snapshot("parent") }, { subagents.snapshot() }, { subagents.modelStatuses("parent") }, { subagents.statuses("parent") })) {
                val t0 = System.nanoTime()
                runCatching(call).onFailure { errors += it }
                val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                maxMs.accumulateAndGet(ms, ::maxOf)
            }
            Thread.sleep(20)
        }
    }

    private inner class OutageRig(root: File, ws: File, faults: MutableFaults? = null, val relaunch: Boolean = true) {
        private val gates = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        private val started = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<SubagentReport>()
        val subagents = Subagents(launcher = SubagentLauncher { spec ->
            check(relaunch) { "Recovery must not relaunch ${spec.sessionId}" }
            flow {
                started += spec.sessionId
                gates.getOrPut(spec.sessionId) { CompletableDeferred() }.await()
                emit(ThreadEvent.TurnCompleted(TurnResult("child-turn", TurnStatus.COMPLETED, "answer-${spec.sessionId}", emptyList())))
            }
        }).also { it.onReport { r -> reports += r } }
        val rt = AgentRuntimeBuilder.create().storage(root).workspaceRoot(ws)
            .storageDriver(if (faults == null) JdbcLogStorage.Factory() else JdbcDriver.factory(faults))
            .modelClient(GoldenScriptedModel(emptyList())).subagents(subagents).build() as DefaultThreadRuntime

        fun complete(id: String) { gates.getOrPut(id) { CompletableDeferred() }.complete(Unit) }
        suspend fun awaitStarted(n: Int) { withTimeout(10_000) { while (started.size < n) delay(10) } }
        suspend fun awaitFinished(parent: String, id: String) {
            withTimeout(25_000) { while (subagents.snapshot(parent).none { it.status.sessionId == id && it.status.state.finished }) delay(25) }
        }
        fun entry(parent: String, id: String) = rt.logs.logs.open(parent)?.read(SubagentsProjection) { it.children[id] }
        suspend fun close() { runCatching { subagents.closeAndJoin() }; runCatching { rt.closeAndJoin() } }
    }

    private suspend fun spawn(subagents: Subagents, parent: String, runId: String = "run-${System.nanoTime()}"): String {
        val result = subagents.execute("spawn_agent", """{"task":"child work"}""", SubagentCall(parent, runId, null))
        val obj = Json.parseToJsonElement(result).jsonObject
        assertEquals("spawn failed: $result", "true", obj["ok"]?.jsonPrimitive?.content)
        return obj.getValue("id").jsonPrimitive.content
    }

    private fun runtime(root: File, subagents: Subagents, workspace: File = temp.newFolder()): AgentRuntime =
        AgentRuntimeBuilder.create().storage(root).workspaceRoot(workspace)
            .storageDriver(JdbcLogStorage.Factory()).modelClient(GoldenScriptedModel(emptyList()))
            .subagents(subagents).build()
}
