@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.trajectory
import cc.noharry.agent.appserver.protocol.EventLogHealthStatus
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.TrajectoryKind
import cc.noharry.agent.appserver.protocol.TrajectorySource
import cc.noharry.agent.appserver.runtime.ActiveRunSnapshot
import cc.noharry.agent.appserver.runtime.RuntimeMultiSessionRuntimeStub
import cc.noharry.agent.appserver.runtime.RuntimeRunScope
import cc.noharry.agent.appserver.runtime.awaitUntil
import cc.noharry.agent.appserver.runtime.RuntimeTurnRequest
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.ThreadLogStatus
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryRepositoryTest {

    @Test
    fun catalogDiscoversPersistedAndInProcessSpansFromTheLog() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-old", startedAt = 100L)),
            activeRuns = listOf(activeSnapshot("run-live", startedAt = 500L)),
        )

        fixture.repository.refreshSession(SESSION)

        val snapshot = fixture.repository.snapshot(SESSION)
        assertEquals(listOf("run-live", "run-old"), snapshot.runGroups.map { it.runId })
        assertTrue(snapshot.runGroups.first().isActive)
        assertEquals(2, snapshot.totalKnownRunCount)
    }

    @Test
    fun runGroupsUseRunIdAsADeterministicTieBreakForEqualStartTimes() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-b", startedAt = 100L), turn("run-a", startedAt = 100L)),
        )

        fixture.repository.refreshSession(SESSION)

        assertEquals(listOf("run-a", "run-b"), fixture.repository.snapshot(SESSION).runGroups.map { it.runId })
    }

    @Test
    fun initialPageShowsSixRunsAndLoadOlderAddsSixMore() = runTest {
        val fixture = fixture(turns = (1..15).map { turn("run-%02d".format(it), startedAt = it * 100L) })

        fixture.repository.refreshSession(SESSION)

        assertEquals(TRAJECTORY_INITIAL_VISIBLE_RUNS, fixture.repository.snapshot(SESSION).runGroups.size)
        assertTrue(fixture.repository.snapshot(SESSION).hasOlderRuns)

        fixture.repository.loadOlderRuns(SESSION)

        assertEquals(
            TRAJECTORY_INITIAL_VISIBLE_RUNS + TRAJECTORY_OLDER_RUN_PAGE,
            fixture.repository.snapshot(SESSION).runGroups.size,
        )
        assertEquals(15, fixture.repository.snapshot(SESSION).totalKnownRunCount)
    }

    @Test
    fun runWithoutDurableEventsStaysEmptyInsteadOfSynthesisingASummary() = runTest {
        val fixture = fixture()

        fixture.repository.refreshSession(SESSION)

        assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
    }

    @Test
    fun durableRunProjectsCanonicalRecordsAndDurableHealth() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-1", startedAt = 100L)),
            events = mapOf("run-1" to listOf(runEvent("a", 1), runEvent("b", 2))),
        )

        fixture.repository.refreshSession(SESSION)

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertEquals(listOf(1L, 2L), group.records.mapNotNull { it.sequence })
        assertEquals(EventLogHealthStatus.COMPLETE, group.health.eventLogStatus)
        assertEquals(cc.noharry.agent.appserver.protocol.EventLogDurability.DURABLE, group.health.durability)
    }

    @Test
    fun readFailureIsReportedAsAFailedLoadNotAsAnUnexpandedRun() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-1", startedAt = 100L)),
            events = mapOf("run-1" to listOf(runEvent("a", 1))),
        )
        fixture.repository.refreshSession(SESSION)
        assertEquals(1, fixture.repository.snapshot(SESSION).runGroups.single().records.size)

        fixture.failReads = true
        fixture.repository.loadRun(SESSION, "run-1")

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertTrue(group.loadFailed)
        assertTrue(group.recordsLoaded)
        assertEquals(listOf(TrajectoryKind.LOAD_ERROR), group.records.map { it.kind })
        assertEquals(TrajectoryEventLogReason.REPLAY_FAILED, group.health.safeReasonCode)
    }

    @Test
    fun readFailureIsRetryableAndRecoversOnceTheReaderWorksAgain() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-1", startedAt = 100L)),
            events = mapOf("run-1" to listOf(runEvent("a", 1), runEvent("b", 2))),
        )
        fixture.failReads = true
        fixture.repository.refreshSession(SESSION)
        assertTrue(fixture.repository.snapshot(SESSION).runGroups.single().loadFailed)

        fixture.failReads = false
        fixture.repository.refreshSession(SESSION)

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertFalse(group.loadFailed)
        assertEquals(listOf(1L, 2L), group.records.mapNotNull { it.sequence })
    }

    @Test
    fun aLateFactDoesNotMarkAFinishedSpanActive() = runTest {
        val fixture = fixture(events = mapOf("run-1" to listOf(
            runEvent("start", 1, type = SessionEventType.RUN_STARTED),
            runEvent("end", 2, type = SessionEventType.RUN_FINISHED, safeMetadata = mapOf("status" to "COMPLETED")),
            runEvent("fact", 3, type = SessionEventType.FACT).copy(payload = SessionEventPayload.Fact("test", "late", body = cc.noharry.agent.spi.SessionJson.Null)),
        )))
        fixture.repository.refreshSession(SESSION)
        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertFalse(group.isActive)
        assertEquals(listOf(1L, 2L, 3L), group.records.map { it.sequence })
    }

    @Test
    fun backgroundSessionEventsBuildItsOwnTrajectoryWithoutTouchingTheSelectedOne() = runTest {
        val fixture = fixture()

        fixture.repository.observeAccepted(
            sessionEvent(
                eventId = "bg-think",
                sessionId = "session-bg",
                runId = "bg-run",
                type = SessionEventType.MODEL_BLOCK,
                safeMetadata = mapOf("kind" to "thinking", "text" to "planning"),
            ),
        )

        assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
        val backgroundGroups = fixture.repository.snapshot("session-bg").runGroups
        assertEquals(1, backgroundGroups.size)
        assertTrue(backgroundGroups.single().records.any { it.kind == TrajectoryKind.THINKING })
    }

    @Test
    fun changeNotificationsCarryTheSessionSoTheHostCanFilterBackgroundRuns() = runTest {
        val fixture = fixture()

        fixture.repository.observeAccepted(sessionEvent(eventId = "s1", sessionId = SESSION, runId = "run-1"))
        fixture.repository.observeAccepted(sessionEvent(eventId = "bg", sessionId = "session-bg", runId = "bg"))

        assertEquals(listOf(SESSION, "session-bg"), fixture.changedSessions)
    }

    @Test
    fun anEventInFullIsGivenWhenAskedForAndNotWithItsRecord() = runTest {
        val fixture = fixture()

        fixture.repository.observeAccepted(sessionEvent(eventId = "s1", sessionId = SESSION, runId = "run-1"))

        val raw = fixture.repository.rawText(SESSION, "$SESSION:1").orEmpty()
        assertTrue(raw, raw.contains("seq=1"))
        assertEquals(null, fixture.repository.rawText(SESSION, "unknown"))
        assertEquals(null, fixture.repository.rawText("session-other", "s1"))
    }

    @Test
    fun acceptedRecordsAreBoundedPerRunWithoutTouchingTheEventLog() = runTest {
        val fixture = fixture()

        repeat(TRAJECTORY_MAX_LIVE_RECORDS_PER_RUN + 25) { index ->
            fixture.repository.observeAccepted(
                sessionEvent(
                    eventId = "evt-$index",
                    sessionId = SESSION,
                    runId = "run-1",
                    sequence = index.toLong() + 1,
                    type = SessionEventType.RUN_STATUS,
                ),
            )
        }

        assertEquals(
            TRAJECTORY_MAX_LIVE_RECORDS_PER_RUN,
            fixture.repository.liveRecordsForTest(SESSION, "run-1").size,
        )
        assertTrue(fixture.sessionRoot(SESSION).isDirectory)
    }

    @Test
    fun dropSessionClearsStateAndDeletesOnlyThatSessionRoot() = runTest {
        val fixture = fixture(
            turns = listOf(turn("run-1", startedAt = 100L)),
            events = mapOf("run-1" to listOf(runEvent("a", 1))),
        )
        fixture.repository.refreshSession(SESSION)
        assertEquals(1, fixture.repository.snapshot(SESSION).runGroups.size)

        fixture.repository.dropSession(SESSION)

        assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
        assertFalse(fixture.sessionRoot(SESSION).exists())
        assertTrue(fixture.sessionRoot("session-other").isDirectory)
    }

    @Test
    fun clearDropsEveryStateAndDeletesAllRoots() = runTest {
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)))
        fixture.repository.refreshSession(SESSION)

        fixture.repository.clear()

        assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
        assertFalse(fixture.baseRoot.exists())
    }

    @Test
    fun clearCanCopyStatesWhileTheLastSessionIsRemoved() = runTest {
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)))
        val sessions = object : ConcurrentHashMap<String, TrajectorySessionState>() {
            override val size: Int
                get() {
                    val count = super.size
                    // Reproduce a removal between the size observation and retrieving the singleton.
                    if (count == 1) remove(SESSION)
                    return count
                }
        }
        DefaultTrajectoryRepository::class.java.getDeclaredField("sessions").apply { isAccessible = true }
            .set(fixture.repository, sessions)
        fixture.repository.refreshSession(SESSION)
        assertEquals(1, fixture.repository.snapshot(SESSION).runGroups.size)

        fixture.repository.clear()

        assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
        assertFalse(fixture.baseRoot.exists())
    }

    @Test
    fun reconcileReplaysTheSameCanonicalIdentityWithoutASecondSource() = runTest {
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)))
        val scope = RuntimeRunScope("run-1", SESSION)
        val event = runEvent(
            eventId = "tool-start",
            sequence = 1,
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "run-1:call-a", "toolName" to "web_search"),
        )
        fixture.repository.observeAccepted(event)

        fixture.repository.reconcile(
            runtime = FakeReaderRuntime(mapOf("run-1" to listOf(event))),
            scope = scope,
        )

        val records = fixture.repository.snapshot(SESSION).runGroups.single { it.runId == "run-1" }.records
        assertEquals(1, records.size)
        assertEquals("event:$SESSION:1", records.single().id.value)
        assertEquals(setOf(TrajectorySource.EVENT_LOG), records.single().sources)
        assertTrue(fixture.repository.snapshot(SESSION).recordAliases.isEmpty())
    }

    /**
     * A failed replay used to default to an empty list, so whenever the health call still
     * succeeded the run rendered as a healthy zero-event trajectory instead of a read failure.
     */
    @Test
    fun reconcileReplayFailureIsReportedAsAFailedLoadNotAnEmptyRun() = runTest {
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)))
        val scope = RuntimeRunScope("run-1", SESSION)

        fixture.repository.reconcile(FakeReaderRuntime(emptyMap(), failReplay = true), scope)

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertTrue(group.loadFailed)
        assertEquals(listOf(TrajectoryKind.LOAD_ERROR), group.records.map { it.kind })
        assertEquals(TrajectoryEventLogReason.REPLAY_FAILED, group.health.safeReasonCode)
    }

    @Test
    fun acceptedAndReplayedSelectionUsesTheSameRecordId() = runTest {
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)))
        val scope = RuntimeRunScope("run-1", SESSION)
        val event = runEvent(
            eventId = "tool-start",
            sequence = 1,
            type = SessionEventType.TOOL_STARTED,
            safeMetadata = mapOf("callId" to "run-1:call-a", "toolName" to "read_file"),
        )
        fixture.repository.observeAccepted(event)
        val acceptedId = fixture.repository.snapshot(SESSION).runGroups.single().records.single().id

        fixture.repository.reconcile(FakeReaderRuntime(mapOf("run-1" to listOf(event))), scope)

        val snapshot = fixture.repository.snapshot(SESSION)
        assertEquals(acceptedId, snapshot.runGroups.single().records.single().id)
        assertEquals(acceptedId, snapshot.resolveRecordAlias(acceptedId))
    }

    @Test
    fun attachWriterPublishesAcceptedEventsWithTheSameIdentityAsReplay() = runTest {
        val fixture = fixture()
        val event = runEvent(eventId = "live-1", sequence = 1, type = SessionEventType.USER_MESSAGE)
        val runtime = FakeReaderRuntime(mapOf("run-1" to listOf(event)))

        val handle = fixture.repository.attachWriter(runtime, SESSION)
        runtime.emit(event)

        val record = fixture.repository.snapshot(SESSION).runGroups.single().records.single()
        assertEquals("event:$SESSION:1", record.id.value)
        assertEquals(setOf(TrajectorySource.EVENT_LOG), record.sources)
        handle.close()
    }

    @Test
    fun aScheduledRefreshKeepsAnOlderRunRequestedWhileTheCatalogLoads() = runTest {
        val oldReplay = CompletableDeferred<Unit>()
        val repository = fixture(
            turns = listOf(turn("older", startedAt = 100L), turn("newest", startedAt = 200L)),
            scope = this,
            replay = { _, runId ->
                if (runId == "older") oldReplay.await()
                listOf(runEvent("start", if (runId == "older") 1 else 2, runId = runId))
            },
        ).repository

        repository.refreshSessionAsync(SESSION)
        // The user's older-run load reaches replay before the refresh coroutine is dispatched.
        val load = launch(start = CoroutineStart.UNDISPATCHED) { repository.loadRun(SESSION, "older") }
        testScheduler.runCurrent()
        oldReplay.complete(Unit)
        load.join()

        val older = repository.snapshot(SESSION).runGroups.single { it.runId == "older" }
        assertTrue("the queued catalog refresh canceled the older run's explicit load", older.recordsLoaded)
    }

    /**
     * A refresh starts a new replay while the old one is held. Its generation and load token
     * own the marker; the old replay must neither clear it nor publish its stale records.
     */
    @Test
    fun staleLoadNeitherClearsTheNewerLoadsMarkerNorPublishesItsResult() = runBlocking {
        val race = ReplayRace()
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)), scope = this, replay = race::replay)
        val oldLoad = launch(Dispatchers.IO) { fixture.repository.loadRun(SESSION, "run-1") }
        try {
            assertTrue(race.oldEntered.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS))
            assertTrue(fixture.repository.snapshot(SESSION).loadingRunIds.contains("run-1"))
            val refresh = launch(Dispatchers.IO) { fixture.repository.refreshSession(SESSION) }
            // A real second replay proves the refresh installed its own generation and load token.
            assertTrue(race.newEntered.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS))
            race.releaseOld.countDown()
            oldLoad.join()
            val midway = fixture.repository.snapshot(SESSION)
            assertTrue("stale load cleared the newer load's marker", midway.loadingRunIds.contains("run-1"))
            assertTrue(midway.runGroups.flatMap { it.records }.none { it.eventId == "$SESSION:1" })
            race.releaseNew.countDown()
            refresh.join()
            val finalSnapshot = fixture.repository.snapshot(SESSION)
            assertTrue(finalSnapshot.loadingRunIds.isEmpty())
            assertEquals(listOf("$SESSION:1", "$SESSION:2"), finalSnapshot.runGroups.single().records.mapNotNull { it.eventId })
        } finally { race.releaseOld.countDown(); race.releaseNew.countDown() }
    }


    @Test
    fun loadedRunLifecycleComesFromCanonicalEventsNotTheTurn() = runTest {
        val events = listOf(
            runEvent("start", 1, type = SessionEventType.RUN_STARTED, safeMetadata = mapOf("status" to "RUNNING")),
            runEvent("status", 2, type = SessionEventType.RUN_STATUS, safeMetadata = mapOf("status" to "FAILED")),
            runEvent("end", 3, type = SessionEventType.RUN_FINISHED, safeMetadata = mapOf("status" to "FAILED")),
        )
        val fixture = fixture(
            turns = listOf(turn("run-1", startedAt = 100L)),
            events = mapOf("run-1" to events),
        )

        fixture.repository.refreshSession(SESSION)

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertEquals("FAILED", group.lifecycleStatus)
        assertEquals("FAILED", group.completionOutcome)
        assertEquals(1_000L, group.startedAtEpochMillis)
        assertEquals(1_000L, group.completedAtEpochMillis)
        assertFalse(fixture.repository.snapshot(SESSION).refreshing)
    }

    @Test
    fun sameGenerationOlderLoadDoesNotOverwriteNewerResult() = runBlocking {
        val race = ReplayRace()
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)), scope = this, replay = race::replay)
        val oldLoad = launch(Dispatchers.IO) { fixture.repository.loadRun(SESSION, "run-1") }
        try {
            assertTrue(race.oldEntered.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS))
            val newLoad = launch(Dispatchers.IO) { fixture.repository.loadRun(SESSION, "run-1") }
            assertTrue("newer load never reached replay", race.newEntered.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS))
            race.releaseOld.countDown()
            oldLoad.join()
            val midway = fixture.repository.snapshot(SESSION)
            assertTrue("older load cleared the newer token", midway.loadingRunIds.contains("run-1"))
            assertTrue(midway.runGroups.flatMap { it.records }.none { it.eventId == "$SESSION:1" })
            race.releaseNew.countDown()
            newLoad.join()
            assertTrue(fixture.repository.snapshot(SESSION).loadingRunIds.isEmpty())
            assertEquals(listOf("$SESSION:1", "$SESSION:2"), fixture.repository.snapshot(SESSION).runGroups.single().records.mapNotNull { it.eventId })
        } finally { race.releaseOld.countDown(); race.releaseNew.countDown() }
    }


    @Test
    fun staleRefreshDoesNotLeaveRefreshingTrue() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = fixture(turns = listOf(turn("run-1", startedAt = 100L)), scope = this, query = {
            entered.countDown()
            check(release.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS)) { "catalog query stuck" }
            listOf(runEvent("old", 1))
        })
        val refresh = launch(Dispatchers.IO) { fixture.repository.refreshSession(SESSION) }
        try {
            assertTrue(entered.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS))
            fixture.repository.dropSession(SESSION)
            release.countDown()
            refresh.join()
            assertFalse(fixture.repository.snapshot(SESSION).refreshing)
            assertTrue(fixture.repository.snapshot(SESSION).runGroups.isEmpty())
        } finally { release.countDown() }
    }


    @Test
    fun reconcileFailureLeavesTheGroupUnknownRatherThanThrowing() = runTest {
        val fixture = fixture()
        val scope = RuntimeRunScope("run-1", SESSION)

        fixture.repository.reconcile(FakeReaderRuntime(emptyMap(), failHealth = true), scope)

        val group = fixture.repository.snapshot(SESSION).runGroups.single()
        assertEquals(EventLogHealthStatus.UNKNOWN, group.health.eventLogStatus)
        assertEquals(TrajectoryEventLogReason.HEALTH_FAILED, group.health.safeReasonCode)
    }

    private fun TestScope.fixture(
        turns: List<SessionTurn> = emptyList(),
        events: Map<String, List<SessionEvent>> = emptyMap(),
        activeRuns: List<ActiveRunSnapshot> = emptyList(),
    ) = Fixture(turns, events, activeRuns, this)

    private fun fixture(
        turns: List<SessionTurn>,
        scope: CoroutineScope,
        replay: (suspend (String, String) -> List<SessionEvent>)? = null,
        query: (suspend (SessionEventQuery) -> List<SessionEvent>)? = null,
    ) = Fixture(turns, emptyMap(), emptyList(), scope, replay, query)

    /** Blocks the actual replay operations, independently of how the gateway acquires its store. */
    private class ReplayRace {
        val oldEntered = CountDownLatch(1)
        val newEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)
        private val replays = AtomicInteger()

        suspend fun replay(id: String, turn: String): List<SessionEvent> {
            check(id == SESSION && turn == "run-1")
            return when (replays.incrementAndGet()) {
                1 -> {
                    oldEntered.countDown()
                    check(releaseOld.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS)) { "old replay stuck" }
                    listOf(sessionEvent(sessionId = SESSION, runId = turn, sequence = 1))
                }
                2 -> {
                    newEntered.countDown()
                    check(releaseNew.await(STALE_TIMEOUT_SEC, TimeUnit.SECONDS)) { "new replay stuck" }
                    listOf(sessionEvent(sessionId = SESSION, runId = turn, sequence = 1),
                        sessionEvent(sessionId = SESSION, runId = turn, sequence = 2))
                }
                else -> error("unexpected replay")
            }
        }
    }

    private companion object {
        fun catalogEvents(turns: List<SessionTurn>, active: List<ActiveRunSnapshot>, events: Map<String, List<SessionEvent>>): List<SessionEvent> {
            val catalog = turns.map { turn -> sessionEvent(sessionId = turn.sessionId, runId = turn.requestId,
                sequence = turn.startedAtEpochMillis, recordedAtEpochMillis = turn.startedAtEpochMillis) } +
                active.map { run -> sessionEvent(sessionId = run.sessionId, runId = run.requestId,
                    sequence = run.startedAtEpochMillis ?: 1, recordedAtEpochMillis = run.startedAtEpochMillis ?: 1) }
            return catalog + events.values.flatten()
        }
    }

    private class Fixture(
        turns: List<SessionTurn>,
        events: Map<String, List<SessionEvent>>,
        activeRuns: List<ActiveRunSnapshot>,
        scope: CoroutineScope,
        private val replayOverride: (suspend (String, String) -> List<SessionEvent>)? = null,
        private val queryOverride: (suspend (SessionEventQuery) -> List<SessionEvent>)? = null,
    ) {
        @Volatile var failReads: Boolean = false
        // Counted by the test while loads on other threads add to it: a copy-on-write list is safe to iterate.
        val changedSessions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val baseRoot: File = Files.createTempDirectory("trajectory-repo-").toFile()
        private val source = FakeReaderRuntime(events, catalog = catalogEvents(turns, activeRuns, events))
        private val gateway = TrajectoryEventLogGateway(object : TrajectoryLogAccess {
            override suspend fun query(query: SessionEventQuery): List<SessionEvent> {
                check(!failReads) { "query unavailable" }
                return queryOverride?.invoke(query) ?: source.querySessionEvents(query)
            }
            override suspend fun replay(id: String, turn: String): List<SessionEvent> {
                check(!failReads) { "replay unavailable" }
                return replayOverride?.invoke(id, turn) ?: source.replaySessionEvents(id, turn)
            }
            override suspend fun health(id: String): ThreadLogStatus {
                check(!failReads) { "health unavailable" }
                return source.logStatus(id)
            }
            override suspend fun delete(id: String) = sessionRoot(id).deleteRecursively()
            override suspend fun clear() = baseRoot.deleteRecursively()
        })

        val repository = DefaultTrajectoryRepository(
            gateway = gateway,
            readTurns = { sessionId -> turns.filter { it.sessionId == sessionId } },
            activeRunSnapshots = { activeRuns },
            ioScope = scope,
            onChanged = { changedSessions += it },
        )

        init {
            sessionRoot(SESSION).mkdirs()
            sessionRoot("session-other").mkdirs()
        }

        fun sessionRoot(sessionId: String): File = File(baseRoot, sessionId)
    }

    private class FakeReaderRuntime(
        private val events: Map<String, List<SessionEvent>>,
        private val failHealth: Boolean = false,
        private val failReplay: Boolean = false,
        private val catalog: List<SessionEvent>? = null,
    ) : RuntimeMultiSessionRuntimeStub() {
        private val listeners = mutableListOf<(SessionEvent) -> Unit>()

        fun emit(event: SessionEvent) {
            listeners.forEach { it(event) }
        }

        override fun subscribeSessionEvents(
            sessionId: String,
            listener: (SessionEvent) -> Unit,
        ): AutoCloseable {
            listeners += listener
            return AutoCloseable { listeners.remove(listener) }
        }

        override fun run(request: RuntimeTurnRequest): Flow<cc.noharry.agent.ThreadEvent> = emptyFlow()



        override suspend fun getRunState(runId: String) = null

        override suspend fun getRuntimeResult(runId: String) = null


        override suspend fun replaySessionEvents(sessionId: String, runId: String): List<SessionEvent> {
            if (failReplay) error("replay unavailable")
            return events[runId].orEmpty()
        }

        override suspend fun querySessionEvents(query: SessionEventQuery): List<SessionEvent> =
            if (query.turnId != null) events[query.turnId].orEmpty() else catalog ?: events.values.flatten()

        override suspend fun logStatus(threadId: String): ThreadLogStatus {
            if (failHealth) error("health unavailable")
            return ThreadLogStatus(threadId, true, true, true)
        }

    }

    private fun runEvent(
        eventId: String,
        sequence: Long,
        runId: String = "run-1",
        type: SessionEventType = SessionEventType.RUN_STARTED,
        safeMetadata: Map<String, String> = emptyMap(),
    ) = sessionEvent(
        eventId = eventId,
        sessionId = SESSION,
        runId = runId,
        sequence = sequence,
        type = type,
        safeMetadata = safeMetadata,
    )

    private fun turn(runId: String, startedAt: Long) = SessionTurn(
        turnId = "turn-$runId",
        requestId = runId,
        runId = runId,
        sessionId = SESSION,
        scene = "",
        userText = "hello",
        startedAtEpochMillis = startedAt,
        completedAtEpochMillis = startedAt + 10L,
        finalStatus = "COMPLETED",
        finalResponse = "done",
        tools = emptyList(),
    )

    private fun activeSnapshot(runId: String, startedAt: Long) = ActiveRunSnapshot(
        sessionId = SESSION,
        runId = runId,
        requestId = runId,
        isActive = true,
        startedAtEpochMillis = startedAt,
        lastRunSummary = null,
        lifecycleStatus = "RUNNING",
        completionOutcome = "UNKNOWN",
        logHealth = "UNKNOWN",
    )
}

private const val SESSION = "session-1"
private const val STALE_TIMEOUT_SEC = 20L
