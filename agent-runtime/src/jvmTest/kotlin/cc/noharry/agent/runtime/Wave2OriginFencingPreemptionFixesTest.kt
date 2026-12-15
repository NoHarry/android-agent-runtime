@file:OptIn(
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
    cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
)

package cc.noharry.agent.runtime

import cc.noharry.agent.Approval
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.InputOrigin
import cc.noharry.agent.InputPart
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.RespondResult
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnErrorCodes
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.kernel.core.loop.RuntimeSteeringQueue
import cc.noharry.agent.kernel.core.tools.InputOriginState
import cc.noharry.agent.runtime.log.JdbcDriver
import cc.noharry.agent.runtime.log.LogFixture
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.all
import cc.noharry.agent.runtime.log.projections.ItemsProjection
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.store.CommitBatch
import cc.noharry.agent.runtime.log.store.LogStorage
import cc.noharry.agent.runtime.log.store.LogStorageDrivers
import cc.noharry.agent.runtime.log.store.LogStorageFactory
import cc.noharry.agent.runtime.log.store.SnapshotRow
import cc.noharry.agent.runtime.thread.DefaultAgentThread
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import cc.noharry.agent.runtime.thread.ThreadCoordination
import cc.noharry.agent.runtime.thread.ThreadReads
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.PostUserInputRequest
import cc.noharry.agent.spi.PostUserInputResult
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.ToolUseResult
import cc.noharry.agent.spi.model.ModelEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2OriginFencingPreemptionFixesTest {
    @Test
    fun firstPostAtAdmissionMergesOriginAndWaitsForTheCanonicalReceiptBeforeAcceptance() = runBlocking {
        val queue = RuntimeSteeringQueue()
        val fixture = LogFixture(JdbcDriver, LogFixture.QUICK)
        val turn = TurnLog(fixture.create("session"), SpanRef("run", "turn"))
        turn.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK))
        val origin = InputOriginState(InputOrigin.Typed())
        val waiting = CompletableDeferred<Unit>()
        val received = CompletableDeferred<Pair<String, InputOrigin?>>()
        val allowReceipt = CountDownLatch(1)
        val request = PostUserInputRequest("run", "first", "steer", "session", origin = InputOrigin.External("other"))
        val post = async(Dispatchers.Default) {
            var result = queue.post(request)
            assertEquals(PostUserInputResult.NotFound, result)
            waiting.complete(Unit)
            withTimeout(5_000) {
                while (result == PostUserInputResult.NotFound) {
                    kotlinx.coroutines.yield()
                    result = queue.post(request)
                }
            }
            result
        }
        try {
            waiting.await()
            queue.admit("run", "session", log = { fact, callId ->
                turn.interaction(fact, callId)
                received.complete(fact.state to origin.current())
                check(allowReceipt.await(5, TimeUnit.SECONDS))
            }, originState = origin)
            val mixed = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
            assertEquals("RECEIVED" to mixed, withTimeout(2_000) { received.await() })
            assertFalse(post.isCompleted)
            allowReceipt.countDown()
            assertEquals(PostUserInputResult.Accepted, post.await())
            turn.flush()
            val receipt = turn.log.all().single { it.recordType == RecordType.INPUT_RECEIVED }
            assertEquals("run", receipt.span)
            assertTrue(turn.log.durableSeq >= receipt.seq)
        } finally {
            allowReceipt.countDown()
            fixture.close()
        }
    }

    @Test
    fun steeringQueueMergesOriginAtomicallyInsidePostBeforeReceiptAndCleansUpOnClose() {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val originState = InputOriginState(initial)
        var originDuringReceipt: InputOrigin? = null
        val queue = RuntimeSteeringQueue()
        queue.admit("run-1", "sess-1", log = { fact, _ ->
            if (fact.state == "RECEIVED") originDuringReceipt = originState.current()
        }, originState = originState)

        val accepted = queue.post(PostUserInputRequest("run-1", "req-1", "steer", "sess-1", origin = InputOrigin.Voice("v-1")))
        assertEquals(PostUserInputResult.Accepted, accepted)
        assertEquals("Origin must merge BEFORE receipt publication", ambiguous, originDuringReceipt)
        assertEquals(ambiguous, originState.current())

        val sameOriginState = InputOriginState(initial)
        queue.admit("run-2", "sess-2", originState = sameOriginState)
        assertEquals(PostUserInputResult.Rejected("SESSION_MISMATCH"), queue.post(PostUserInputRequest("run-2", "r2", "x", "wrong", origin = InputOrigin.External("ext"))))
        assertEquals("Rejected steer must not mutate origin", initial, sameOriginState.current())
        queue.close("run-2", "COMPLETED")
        assertEquals(PostUserInputResult.RunNotActive, queue.post(PostUserInputRequest("run-2", "r3", "x", "sess-2", origin = InputOrigin.External("ext"))))
        assertEquals(initial, sameOriginState.current())
    }

    @Test
    fun concurrentSteerDuringApprovalWithoutAwaitingSteerAndLiveApprovalDynamicOrigin() = runBlocking {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val hook = ConfirmOriginHook("mcp__svc__mutate")
        val provider = CapturingOriginProvider("mutate")
        val model = singleMutateModel()
        val approvalSeen = CompletableDeferred<Approval>()
        val receiptObservedApprovalOrigin = CompletableDeferred<InputOrigin?>()
        threadBuilder(model).tools(provider).hook(hook).build().use { runtime ->
            val thread = runtime.startThread()
            val runDeferred = async {
                val events = mutableListOf<ThreadEvent>()
                thread.runStreamed(TurnInput(listOf(InputPart.Text("go")), origin = initial)).collect { event ->
                    events += event
                    if (event is ThreadEvent.ItemStarted && event.item is Approval) {
                        approvalSeen.complete(event.item as Approval)
                    } else if (event is ThreadEvent.ItemStarted && event.item is ThreadItem.UserMessage &&
                        (event.item as ThreadItem.UserMessage).requestId == "steer-race-1"
                    ) {
                        // Approve IMMEDIATELY upon seeing steering receipt, WITHOUT awaiting thread.steer()!
                        val retained = approvalSeen.await()
                        receiptObservedApprovalOrigin.complete(retained.origin)
                        assertEquals(RespondResult.ACCEPTED, retained.approve())
                    }
                }
                events
            }
            val retainedApproval = withTimeout(5_000L) { approvalSeen.await() }
            assertEquals(initial, retainedApproval.origin)
            val steerJob = async { thread.steer("external steer", SteerOptions(requestId = "steer-race-1", origin = InputOrigin.External("webhook"))) }
            assertEquals(ambiguous, withTimeout(5_000L) { receiptObservedApprovalOrigin.await() })
            assertEquals(SteerResult.ACCEPTED, withTimeout(5_000L) { steerJob.await() })
            val events = withTimeout(5_000L) { runDeferred.await() }
            assertTurnEvents(events)
            assertEquals(TurnStatus.COMPLETED, (events.last() as ThreadEvent.TurnCompleted).result.status)
            assertEquals(ambiguous, provider.origins.single())
            assertEquals(listOf<InputOrigin?>(initial, ambiguous), hook.preToolOrigins)
            assertEquals(listOf<InputOrigin?>(ambiguous), hook.postToolOrigins)
            assertEquals(listOf<InputOrigin?>(ambiguous), hook.finishedOrigins)
            assertTrue(thread.items().filterIsInstance<Approval>().all { it.origin == null })
        }
    }

    @Test
    fun liveApprovalPendingRequestsAndItemsExposeUpdatedAmbiguousOriginAfterMixedSteer() = runBlocking {
        val initial = InputOrigin.Typed(mapOf("client" to "cli"))
        val ambiguous = InputOrigin.Ambiguous(InputOrigin.MIXED_INPUT_ORIGINS_REASON)
        val hook = ConfirmOriginHook("mcp__svc__mutate")
        val provider = CapturingOriginProvider("mutate")
        val approvalSeen = CompletableDeferred<Approval>()
        threadBuilder(singleMutateModel()).tools(provider).hook(hook).build().use { runtime ->
            val thread = runtime.startThread()
            val runDeferred = async {
                thread.runStreamed(TurnInput(listOf(InputPart.Text("go")), origin = initial)).collect { event ->
                    if (event is ThreadEvent.ItemStarted && event.item is Approval) approvalSeen.complete(event.item as Approval)
                }
            }
            val retained = withTimeout(5_000L) { approvalSeen.await() }
            assertEquals(initial, retained.origin)
            assertEquals(initial, thread.pendingRequests().filterIsInstance<Approval>().single().origin)
            assertEquals(initial, thread.items().filterIsInstance<Approval>().single().origin)

            assertEquals(SteerResult.ACCEPTED, thread.steer("mixed steer", SteerOptions(origin = InputOrigin.Voice("ch-9"))))
            assertEquals(ambiguous, retained.origin)
            assertEquals(ambiguous, thread.pendingRequests().filterIsInstance<Approval>().single().origin)
            assertEquals(ambiguous, thread.items().filterIsInstance<Approval>().single().origin)

            assertEquals(RespondResult.ACCEPTED, retained.approve())
            withTimeout(5_000L) { runDeferred.await() }
            assertEquals(ambiguous, retained.origin)
            assertNull(thread.items().filterIsInstance<Approval>().single().origin)
        }
    }

    @Test
    fun producerPausedAfterCollectionCannotReplayAnotherGenerationsTurn() = runBlocking {
        assertStaleReplayRejected(afterLookup = false)
        assertStaleReplayRejected(afterLookup = true)
    }

    private suspend fun assertStaleReplayRejected(afterLookup: Boolean) = kotlinx.coroutines.coroutineScope {
        limitedThreadBuilder(GatedThreadModel()).build().use { runtime ->
            val options = ThreadOptions(threadId = "delayed-producer")
            val original = runtime.startThread(options)
            if (afterLookup) original.record(RecordedTurn("old", "old reply", "host", turnId = "same"))
            val paused = AtomicBoolean(true)
            val dispatches = LinkedBlockingQueue<Runnable>()
            val dispatcher = Executor { if (paused.get()) dispatches.add(it) else it.run() }.asCoroutineDispatcher()
            val result = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                runCatching { original.run("original", TurnOptions(turnId = "same")) }
            }
            if (afterLookup) {
                val log = checkNotNull((runtime as DefaultThreadRuntime).threadLogOrNull(original.id))
                log.lock.withLock { dispatches.remove().run() }
            }
            val resume = checkNotNull(dispatches.poll(5, TimeUnit.SECONDS))
            runtime.deleteThread(original.id)
            val replacement = runtime.startThread(options)
            replacement.record(RecordedTurn("new", "private reply", "host", turnId = "same"))
            paused.set(false)
            resume.run()
            val failure = withTimeout(5_000) { result.await() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && "deleted" in failure.message.orEmpty())
            assertEquals("private reply", replacement.run("duplicate", TurnOptions(turnId = "same")).finalResponse)
        }
    }

    @Test
    fun fencedRecordNeverReturnsNewGenerationResultOnDeleteRecreateSameTurnId() = runBlocking {
        val root = threadRoot()
        AgentRuntimeBuilder.create().storage(File(root, "storage")).buildStore().use { runtime ->
            val handle0 = runtime.startThread(ThreadOptions(threadId = "fenced-same-id"))
            assertEquals(0L, handle0.generation)

            runtime.deleteThread("fenced-same-id")
            val handle1 = runtime.startThread(ThreadOptions(threadId = "fenced-same-id"))
            assertEquals(1L, handle1.generation)
            val gen1Result = handle1.record(RecordedTurn("g1", "gen1-reply", "host", turnId = "dup-id"))
            assertEquals("gen1-reply", gen1Result.finalResponse)

            val staleFencedOld = runCatching {
                handle0.record(RecordedTurn("g0", "gen0-reply", "host", turnId = "dup-id", expectedGeneration = 0L))
            }.exceptionOrNull()
            assertTrue(staleFencedOld is IllegalStateException)
            assertTrue(staleFencedOld?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))

            val staleFencedNew = runCatching {
                handle1.record(RecordedTurn("g0", "gen0-reply", "host", turnId = "dup-id", expectedGeneration = 0L))
            }.exceptionOrNull()
            assertTrue(staleFencedNew is IllegalStateException)
            assertTrue(staleFencedNew?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))

            val staleUnfencedOld = runCatching {
                handle0.record(RecordedTurn("g0", "gen0-reply", "host", turnId = "dup-id"))
            }.exceptionOrNull()
            assertTrue(staleUnfencedOld is IllegalStateException)
            assertTrue(staleUnfencedOld?.message.orEmpty().contains("deleted", ignoreCase = true))
        }
    }

    @Test
    fun queuedFencedRecordRejectsWithGenerationMismatchEvenIfRecreatedWithSameTurnId() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model).build().use { runtime ->
            val handle0 = runtime.startThread(ThreadOptions(threadId = "queued-same-id"))
            val active = async { handle0.run("active") }
            model.entered.receive()
            val queued = async {
                runCatching {
                    handle0.record(RecordedTurn("g0", "g0-reply", "host", turnId = "same-id", expectedGeneration = 0L))
                }.exceptionOrNull()
            }
            runtime.awaitQueued(1)
            runtime.deleteThread("queued-same-id")
            val handle1 = runtime.startThread(ThreadOptions(threadId = "queued-same-id"))
            handle1.record(RecordedTurn("g1", "g1-reply", "host", turnId = "same-id"))

            assertEquals(TurnErrorCodes.THREAD_DELETED, active.await().error?.code)
            val failure = withTimeout(5_000L) { queued.await() }
            assertTrue(failure is IllegalStateException)
            assertTrue(failure?.message.orEmpty().startsWith(TurnErrorCodes.GENERATION_MISMATCH))
        }
    }

    @Test
    fun buildStoreAsyncAndBuildAsyncCloseConstructedRuntimeWhenCancelledDuringBuild() = runBlocking {
        for (modelFree in listOf(true, false)) {
            val storageDir = File(threadRoot(), "storage-$modelFree")
            val closedCount = AtomicInteger(0)
            val jobRef = AtomicReference<Job?>(null)
            val baseDriver = LogStorageDrivers.choose(storageDir, null)
            val cancellingDriver = object : LogStorageFactory {
                override val name: String = baseDriver.name
                override fun open(database: File, readOnly: Boolean, init: () -> CommitBatch): LogStorage {
                    val storage = baseDriver.open(database, readOnly, init)
                    jobRef.get()?.cancel()
                    return storage
                }
                override fun syncDirectory(dir: File) = baseDriver.syncDirectory(dir)
            }
            val builder = AgentRuntimeBuilder.create()
                .storage(storageDir)
                .storageDriver(cancellingDriver)
                .registerCloseable(AutoCloseable { closedCount.incrementAndGet() })
            if (!modelFree) builder.model(ThreadScriptModel(emptyList()))

            val started = CompletableDeferred<Unit>()
            val job = launch {
                started.await()
                if (modelFree) builder.buildStoreAsync() else builder.buildAsync()
            }
            jobRef.set(job)
            started.complete(Unit)
            job.join()

            assertTrue("Cancelled build job must be cancelled", job.isCancelled)
            assertEquals("Constructed runtime must close registered closeables on cancellation", 1, closedCount.get())
            assertTrue(
                "Cancelled build must not leak ThreadAdmission owner",
                ThreadCoordination.forRoot(storageDir).admission.owners().isEmpty(),
            )
            // Verify writer.lock was released by opening a fresh writer runtime on the same directory.
            AgentRuntimeBuilder.create().storage(storageDir).buildStore().use { reopened ->
                val th = reopened.startThread(ThreadOptions(threadId = "after-cancel"))
                assertEquals(TurnStatus.COMPLETED, th.record(RecordedTurn("hi", "ok", "host")).status)
            }
        }
    }

    @Test
    fun itemsProjectionVersionIsTenAndRefoldsVersionNineSnapshots() {
        assertEquals(10, ItemsProjection.version)
        LogFixture(cc.noharry.agent.runtime.log.JdbcDriver, LogFixture.QUICK, registered = { listOf(ItemsProjection) }).use { fixture ->
            val log = fixture.create()
            val span = SpanRef("exec-1", "t-1")
            log.append(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK), span)
            log.append(UserMessageRecord("hi"), span)
            log.append(RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 0, toolCalls = 0, usage = LoggedUsage()), span)
            log.flushBlocking()
            val encoded = log.read(ItemsProjection) { ItemsProjection.encode(it).toString().toByteArray() }
            fixture.logs.close()
            fixture.raw().use { raw ->
                raw.putSnapshot(log.logId, ItemsProjection.id, listOf(SnapshotRow(log.logId, ItemsProjection.id, 0, 9, log.lastSeq, 0, encoded)))
            }
            val reopened = fixture.reopen().open(LogFixture.THREAD)!!
            assertEquals("done", ThreadReads(TraceRedactor { it }).finished(reopened, "t-1")?.finalResponse)
        }
    }

    @Test
    fun duplicatePausedAfterLookupReplaysInsteadOfPreemptingTheNextActiveAndQueuedTurns() = runBlocking {
        for (policy in listOf(SessionRunConflictPolicy.REPLACE_LATEST, SessionRunConflictPolicy.CANCEL_AND_REPLACE)) {
            val model = GatedThreadModel()
            limitedThreadBuilder(model, perThread = 2, total = 3).build().use { runtime ->
                val thread = runtime.startThread()
                val first = async { thread.run("A", TurnOptions(turnId = "a")) }
                model.entered.receive()
                val next = async { thread.run("B", TurnOptions(turnId = "b")) }
                runtime.awaitQueued(1)
                val last = async { thread.run("C", TurnOptions(turnId = "c")) }
                runtime.awaitQueued(2)

                // Drive the duplicate's channelFlow producer to its IO lookup, then hold the return continuation.
                val paused = AtomicBoolean(true)
                val dispatches = LinkedBlockingQueue<Runnable>()
                val dispatcher = Executor { if (paused.get()) dispatches.add(it) else it.run() }.asCoroutineDispatcher()
                val duplicate = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                    thread.run("duplicate", TurnOptions(turnId = "a", onConflict = policy))
                }
                val log = checkNotNull((runtime as DefaultThreadRuntime).threadLogOrNull(thread.id))
                log.lock.withLock { dispatches.remove().run() }
                val resumeAfterRead = checkNotNull(dispatches.poll(5, TimeUnit.SECONDS))
                paused.set(false)

                model.release.send(Unit)
                val completed = first.await()
                model.entered.receive()
                runtime.awaitQueued(1)
                assertEquals("b", thread.activeTurnHandle()?.turnId)
                resumeAfterRead.run()
                assertEquals(completed.finalResponse, withTimeout(5_000) { duplicate.await() }.finalResponse)
                assertFalse(next.isCompleted)
                assertFalse(last.isCompleted)
                model.release.send(Unit)
                assertEquals(TurnStatus.COMPLETED, next.await().status)
                model.entered.receive()
                model.release.send(Unit)
                assertEquals(TurnStatus.COMPLETED, last.await().status)
                assertEquals(3, model.requests.size)
            }
        }
    }

    @Test
    fun replaceLatestWithDuplicateActiveTurnIdPreservesActiveAndQueuedTurnsAndReplaysResult() = runBlocking {
        for (policy in listOf(SessionRunConflictPolicy.REPLACE_LATEST, SessionRunConflictPolicy.CANCEL_AND_REPLACE)) {
            val model = GatedThreadModel()
            limitedThreadBuilder(model, perThread = 2, total = 3).build().use { runtime ->
                val thread = runtime.startThread()
                val active = async { thread.run("turn-a-input", TurnOptions(turnId = "turn-a")) }
                model.entered.receive()
                val queued = async { thread.run("turn-b-input", TurnOptions(turnId = "turn-b")) }
                runtime.awaitQueued(1)

                val duplicate = async { thread.run("turn-a-dup", TurnOptions(turnId = "turn-a", onConflict = policy)) }
                runtime.awaitQueued(2)
                assertFalse("Duplicate active turnId must not cancel active turn", active.isCompleted)
                assertFalse("Duplicate active turnId must not evict queued turn", queued.isCompleted)

                model.release.send(Unit)
                val activeResult = withTimeout(5_000L) { active.await() }
                assertEquals(TurnStatus.COMPLETED, activeResult.status)

                model.entered.receive()
                model.release.send(Unit)
                assertEquals(TurnStatus.COMPLETED, withTimeout(5_000L) { queued.await() }.status)

                val replayResult = withTimeout(5_000L) { duplicate.await() }
                assertEquals(TurnStatus.COMPLETED, replayResult.status)
                assertEquals(activeResult.turnId, replayResult.turnId)
                assertEquals(activeResult.finalResponse, replayResult.finalResponse)
                assertEquals(listOf("turn-a-input", "turn-b-input"), model.requests.map { it.messages.last { m -> m.role == "user" }.content })
            }
        }
    }

    @Test
    fun replaceLatestDuplicateActiveTurnIdWhenQueueFullRejectsWithoutDestroyingActiveOrQueued() = runBlocking {
        val model = GatedThreadModel()
        limitedThreadBuilder(model, perThread = 1, total = 3).build().use { runtime ->
            val thread = runtime.startThread()
            val active = async { thread.run("turn-a", TurnOptions(turnId = "turn-a")) }
            model.entered.receive()
            val queued = async { thread.run("turn-b", TurnOptions(turnId = "turn-b")) }
            runtime.awaitQueued(1)

            val rejected = withTimeout(2_000L) {
                thread.run("turn-a-dup", TurnOptions(turnId = "turn-a", onConflict = SessionRunConflictPolicy.REPLACE_LATEST))
            }
            assertEquals(TurnErrorCodes.SESSION_QUEUE_FULL, rejected.error?.code)
            assertFalse(active.isCompleted)
            assertFalse(queued.isCompleted)

            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, active.await().status)
            model.entered.receive()
            model.release.send(Unit)
            assertEquals(TurnStatus.COMPLETED, queued.await().status)
        }
    }

    private fun singleMutateModel(): ThreadScriptModel = ThreadScriptModel(
        listOf(
            listOf(ModelEvent.ToolCall("s1", "search_tools", """{"query":"mutate"}"""), ModelEvent.Completed),
            listOf(ModelEvent.ToolCall("c1", "mcp__svc__mutate", """{"target":"x"}"""), ModelEvent.Completed),
            finishEvents("confirmed"),
        ),
    )

    private class CapturingOriginProvider(private val toolName: String) : ToolProvider {
        override val providerId: String = "svc"
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        val origins = CopyOnWriteArrayList<InputOrigin?>()
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor(toolName, "Test tool", """{"type":"object","additionalProperties":true}"""),
        )
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            origins += context.origin
            return ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
    }

    @Test
    fun staleProjectionReadNeverFoldsReplacementRecords() = runBlocking {
        val pause = AtomicBoolean()
        val lookup = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val inputs = CopyOnWriteArrayList<String>()
        val projection = object : LogProjection<Int> {
            override val id: String get() {
                // Registration lookup is between the initial handle check and resolving the log.
                if (pause.compareAndSet(true, false)) {
                    lookup.complete(Unit)
                    check(resume.await(10, TimeUnit.SECONDS))
                }
                return "input-count"
            }
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int {
                val message = event.payload as? SessionEventPayload.UserMessage ?: return state
                inputs += message.text
                return state + 1
            }
        }
        limitedThreadBuilder(GatedThreadModel()).projection(projection).build().use { runtime ->
            val options = ThreadOptions(threadId = "projection-generation")
            val stale = runtime.startThread(options)
            stale.record(RecordedTurn("old", "reply", "host"))
            pause.set(true)
            val read = async(Dispatchers.Default) { runCatching { stale.read(projection) } }
            val fresh = try {
                withTimeout(5_000) { lookup.await() }
                runtime.deleteThread(stale.id)
                runtime.startThread(options).also { it.record(RecordedTurn("private", "reply", "host")) }
            } finally { resume.countDown() }
            assertTrue(read.await().exceptionOrNull() is IllegalStateException)
            assertTrue(inputs.isEmpty())
            assertEquals(1, fresh.read(projection))
            assertEquals(listOf("private"), inputs)
        }
    }

    @Test
    fun staleThreadHandleItemsRejectAfterDeleteAndRecreateWithSameId() = runBlocking {
        limitedThreadBuilder(GatedThreadModel(), perThread = 2, total = 2).build().use { runtime ->
            val stale = runtime.startThread(ThreadOptions(threadId = "t-stale-items"))
            stale.record(RecordedTurn("old prompt", "old reply", "host", turnId = "old-turn"))
            val paused = AtomicBoolean(true)
            val dispatches = LinkedBlockingQueue<Runnable>()
            val dispatcher = Executor { if (paused.get()) dispatches.add(it) else it.run() }.asCoroutineDispatcher()
            try {
                val log = checkNotNull((runtime as DefaultThreadRuntime).threadLogOrNull("t-stale-items"))
                kotlinx.coroutines.supervisorScope {
                    val pendingRead = log.lock.withLock {
                        async(dispatcher, start = CoroutineStart.UNDISPATCHED) { stale.items() }
                    }
                    val resumeAfterIo = checkNotNull(dispatches.poll(5, TimeUnit.SECONDS))
                    paused.set(false)

                    runtime.deleteThread("t-stale-items")
                    val fresh = runtime.startThread(ThreadOptions(threadId = "t-stale-items"))
                    fresh.record(RecordedTurn("new secret", "new reply", "host", turnId = "new-turn"))
                    resumeAfterIo.run()
                    assertTrue(runCatching { withTimeout(3_000) { pendingRead.await() } }.exceptionOrNull() is IllegalStateException)
                    assertTrue(runCatching { stale.items() }.exceptionOrNull() is IllegalStateException)
                    assertTrue(runCatching { stale.status() }.exceptionOrNull() is IllegalStateException)
                    assertTrue(runCatching { stale.pendingRequests() }.exceptionOrNull() is IllegalStateException)
                    assertEquals(2, fresh.items().size)
                }
            } finally {
                paused.set(false)
                while (true) {
                    (dispatches.poll() ?: break).run()
                }
            }
        }
    }

    private class ConfirmOriginHook(private val confirmTool: String) : RuntimeHook {
        val preToolOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val postToolOrigins = CopyOnWriteArrayList<InputOrigin?>()
        val finishedOrigins = CopyOnWriteArrayList<InputOrigin?>()
        override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
            if (call.toolName == confirmTool) preToolOrigins += context.origin
            return if (call.toolName == confirmTool && !context.approvedConfirmation) {
                HookDecision.RequireConfirmation("policy", "Approve ${call.toolName}?")
            } else HookDecision.Allow()
        }
        override suspend fun onPostToolUse(call: ToolUse, result: ToolUseResult, context: HookContext) {
            if (call.toolName == confirmTool) postToolOrigins += context.origin
        }
        override suspend fun onTurnFinished(result: TurnResult, context: HookContext) {
            finishedOrigins += context.origin
        }
    }
}
