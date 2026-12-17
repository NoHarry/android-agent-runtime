@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.session

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.InputPart
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.ExtensionWorkRequest
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionPage as StoreSessionPage
import cc.noharry.agent.store.SessionQuery as StoreSessionQuery
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalEncodingApi::class)
class SessionCoreTest {
    @Test
    fun redactorMasksPlainEscapedPercentBase64AndSplitsHostVsModel() = runTest {
        val redactor = RecordRedactor()
        val secret = "top-secret-token-42"
        val handle = redactor.register { listOf(secret) }
        val b64 = Base64.Default.encode(secret.encodeToByteArray())
        val raw = "plain=$secret b64=$b64 auth=Bearer hdr-val-999"

        val modelView = redactor.redactModelPayload(raw)
        assertFalse(secret in modelView)
        assertFalse(b64 in modelView)
        assertTrue("Bearer hdr-val-999" in modelView)

        val hostView = redactor.redactHostView(raw)
        assertFalse(secret in hostView)
        assertFalse("hdr-val-999" in hostView)
        assertTrue("Bearer ${RecordRedactor.REDACTED}" in hostView)

        val jsonHost = redactor.redactHostView("""{"token":"abc","ok":"yes"}""")
        assertTrue(RecordRedactor.REDACTED in jsonHost)
        assertTrue("\"ok\":\"yes\"" in jsonHost)

        val unpaired = "hi\uD800there"
        assertEquals("hi\uFFFDthere", redactor.redactModelPayload(unpaired))
        assertFailsWith<IllegalArgumentException> { redactor.redactJson("""{"n":NaN}""") }

        handle.close()
        assertEquals(0, redactor.supplierCount())
        assertTrue(secret in redactor.redactModelPayload(secret))
    }

    @Test
    fun codecRoundtripsKernelExtensionAndUnknownEventsWithRedaction() = runTest {
        val redactor = RecordRedactor()
        redactor.register { listOf("secret-api-key-999") }
        val stream = StreamId("s-codec")
        val events = listOf(
            KernelEvent.TurnStarted(TurnId("t1"), "sp1", "key=secret-api-key-999"),
            KernelEvent.ToolStarted(TurnId("t1"), "c1", "ac_set", ToolSource.BACKEND, argumentsJson = """{"temp":22}"""),
            KernelEvent.ToolResult(TurnId("t1"), "c1", "ac_set", "done"),
            KernelEvent.ApprovalAsked(TurnId("t1"), "a1", "c1", "ac_set", "{}", "device", "confirm", "dig1"),
            KernelEvent.ApprovalDecided(TurnId("t1"), "a1", ApprovalState.APPROVED, decidedBy = "user"),
            KernelEvent.Extension("board", "post_added", """{"msg":"hi secret-api-key-999"}"""),
            KernelEvent.TurnFinished(TurnId("t1"), "sp1", TurnStatus.COMPLETED, "All set", usage = Usage(10, 5)),
        )
        events.forEachIndexed { i, ev ->
            val pending = SessionEventCodec.encode(stream, ev, recordedAtEpochMillis = 100L + i, redactor = redactor)
            assertFalse("secret-api-key-999" in pending.payloadJson)
            val stored = cc.noharry.agent.store.StoredEvent(stream, i + 1L, 1L, pending.turnId, pending.spanId, pending.type, pending.recordedAtEpochMillis, pending.payloadJson)
            val decoded = SessionEventCodec.decode(stored)
            assertEquals(ev::class, decoded::class)
        }
        val unknown = cc.noharry.agent.store.StoredEvent(stream, 99L, 1L, null, null, "v2.future.event", 10L, """{"x":1}""")
        assertIs<KernelEvent.Unknown>(SessionEventCodec.decode(unknown))
    }

    @Test
    fun projectorEnforcesOrderingRedactionRepairAndNonDoubleCountedUsage() = runTest {
        val store = MemorySessionStore()
        val redactor = RecordRedactor()
        val coordinator = TreeCoordinator(store, redactor, backgroundScope, nowMillis = { 1000L })
        val dir = SessionDirectory(coordinator)
        val created = dir.createSession(SessionOptions(sessionId = SessionId("s-proj")))
        val sid = created.id
        val stream = StreamId.forSession(sid)
        val tid = TurnId("t1")
        val batch = listOf(
            KernelEvent.TurnStarted(tid, "sp1", "use Bearer tok-12345"),
            KernelEvent.ToolStarted(tid, "c1", "unlock", ToolSource.BACKEND, argumentsJson = """{"token":"raw-tok"}"""),
            KernelEvent.ApprovalAsked(tid, "a1", "c1", "unlock", """{"token":"raw-tok"}""", "car", "Bearer tok-12345", "d1"),
            KernelEvent.UsageRecorded(tid, Usage(inputTokens = 100, outputTokens = 20), isTerminal = false),
            KernelEvent.TurnRepaired(tid, "sp1", "crash", repairedCallIds = listOf("c1"), repairedApprovalIds = listOf("a1")),
            KernelEvent.TurnFinished(tid, "sp1", TurnStatus.INTERRUPTED, "", usage = Usage(inputTokens = 100, outputTokens = 20)),
        ).map { SessionEventCodec.encode(stream, it, turnId = tid, spanId = "sp1", recordedAtEpochMillis = 1001L, redactor = redactor) }
        assertIs<CommitResult.Committed>(coordinator.commit(TreeId(sid.value), TreeCommitRequest(OperationId("op1"), events = batch)))

        val proj = dir.project(sid)
        assertEquals(SessionStatus.IDLE, proj.summary.status)
        assertTrue(proj.openToolCalls.isEmpty())
        assertTrue(proj.openApprovals.isEmpty())
        assertEquals(Usage(inputTokens = 100, outputTokens = 20), proj.totalUsage)
        val user = assertIs<SessionItem.UserMessage>(proj.items[0])
        assertEquals(ItemId("2"), user.id)
        assertFalse("tok-12345" in user.input.first().toString())
        val tool = assertIs<SessionItem.ToolCall>(proj.items[1])
        assertEquals(SessionProjector.TOOL_OUTCOME_UNKNOWN, tool.output)
        assertEquals(ItemStatus.FAILED, tool.status)
        assertFalse("raw-tok" in tool.arguments)
        assertEquals(SessionProjector.TOOL_OUTCOME_UNKNOWN, proj.modelHistory.last().content)
        coordinator.quiesceAll()
    }

    @Test
    fun treeCoordinatorEnforcesActiveOnlyLeaseStaleEpochAndExtensionStream() = runTest {
        val store = MemorySessionStore()
        val redactor = RecordRedactor()
        var now = 2000L
        val coordinator = TreeCoordinator(store, redactor, backgroundScope, nowMillis = { now })
        val dir = SessionDirectory(coordinator)
        val s = dir.createSession(SessionOptions(sessionId = SessionId("s-ext")))
        val treeId = TreeId(s.id.value)
        assertEquals(0, coordinator.activeTreeCount())

        val pin1 = assertIs<TreePinResult.Acquired>(coordinator.acquirePin(treeId)).pin
        val staleEpoch = pin1.epoch
        assertEquals(1, coordinator.activeTreeCount())
        pin1.release()
        assertEquals(0, coordinator.activeTreeCount())

        val pin2 = assertIs<TreePinResult.Acquired>(coordinator.acquirePin(treeId)).pin
        assertTrue(pin2.epoch > staleEpoch)
        val staleRes = coordinator.commit(treeId, TreeCommitRequest(OperationId("stale"), epoch = staleEpoch))
        assertIs<CommitResult.StaleEpoch>(staleRes)
        pin2.release()

        val collected = async { coordinator.eventsFlow(s.id, treeId, SessionCursor.START).take(1).toList() }
        val contribution = ExtensionContribution(
            operationId = "ext-op-1", streamId = s.id.value, durability = ExtensionDurability.BARRIER,
            events = listOf(ExtensionEventRecord("board", "note", """{"token":"secret-v","text":"hello"}""")),
            work = listOf(ExtensionWorkRequest("w-ext-1", s.id.value, "board.notify", """{"id":1}""")),
        )
        assertIs<CommitResult.Committed>(coordinator.contributeExtension(treeId, contribution))
        now = 9999L
        assertIs<CommitResult.Duplicate>(coordinator.contributeExtension(treeId, contribution))
        val mutated = contribution.copy(work = listOf(ExtensionWorkRequest("w-ext-1", s.id.value, "board.notify", """{"id":2}""")))
        assertIs<CommitResult.Conflict>(coordinator.contributeExtension(treeId, mutated))
        val received = assertIs<SessionEvent.Extension>(collected.await().single())
        assertEquals("board", received.namespace)
        assertEquals("note", received.eventType)
        assertEquals(received.cursor.seq, received.sequence)
        assertFalse("secret-v" in received.payloadJson)
        assertEquals(1, store.listPendingWork(treeId, StreamId.forSession(s.id)).size)
        assertEquals(0, coordinator.activeTreeCount())
    }

    @Test
    fun directoryEnforcesFailClosedOpenPartialListUserTitleForkAndTombstone() = runTest {
        val backing = MemorySessionStore()
        val partialStore = PartialPageSessionStore(backing)
        val coordinator = TreeCoordinator(partialStore, RecordRedactor(), backgroundScope, nowMillis = { 3000L })
        val dir = SessionDirectory(coordinator)

        assertFailsWith<NoSuchElementException> { dir.openSession(SessionId("missing")) }
        val s1 = dir.createSession(SessionOptions(sessionId = SessionId("s-root"), alias = "car", title = "My Car"))
        assertEquals("My Car", dir.openByAlias("car").title)
        assertTrue(dir.listSessions(SessionQuery()).partial)

        val autoRes = dir.updateMetadata(s1.id, title = "Auto Title", titleIsUserSet = false)
        assertEquals("My Car", autoRes.title)
        val userRes = dir.updateMetadata(s1.id, title = "Renamed Car", titleIsUserSet = true, pinned = true)
        assertEquals("Renamed Car", userRes.title)
        assertTrue(userRes.pinned)

        val stream = StreamId.forSession(s1.id)
        val e1 = SessionEventCodec.encode(stream, KernelEvent.TurnStarted(TurnId("t1"), "sp1", "turn one"), TurnId("t1"), "sp1", 3001L, coordinator.redactor)
        val e2 = SessionEventCodec.encode(stream, KernelEvent.TurnStarted(TurnId("t2"), "sp2", "turn two"), TurnId("t2"), "sp2", 3002L, coordinator.redactor)
        assertIs<CommitResult.Committed>(coordinator.commit(TreeId(s1.id.value), TreeCommitRequest(OperationId("turns"), events = listOf(e1, e2))))

        val forked = dir.forkSession(s1.id, atTurnId = TurnId("t1"), options = SessionOptions(sessionId = SessionId("s-fork")))
        val forkedSnap = dir.snapshot(forked.id)
        assertEquals(1, forkedSnap.items.size)
        assertFailsWith<NoSuchElementException> { dir.forkSession(s1.id, atTurnId = TurnId("no-such-turn")) }

        val oldHandle = DefaultAgentSession(s1.id, TreeId(s1.id.value), dir, coordinator) { _, _, _, _, _ -> error("unreachable") }
        assertTrue(dir.deleteSession(s1.id))
        dir.createSession(SessionOptions(sessionId = SessionId("s-new"), alias = "car"))
        assertFailsWith<NoSuchElementException> { oldHandle.snapshot() }
        assertFailsWith<NoSuchElementException> { oldHandle.startTurn(TurnInput(listOf(InputPart.Text("hi"))), TurnOptions()) }
        coordinator.quiesceAll()
    }

    @Test
    fun redactorCloseUnderMutexContentionDoesNotCrashOrResurrectOnRefresh() = runTest {
        val redactor = RecordRedactor()
        var closeTarget: AutoCloseable? = null
        var triggerClose = false
        val closedSecret = "closed-secret-value-111"
        val keptSecret = "active-secret-value-222"
        val keptHandle = redactor.register {
            if (triggerClose) {
                triggerClose = false
                closeTarget?.close()
            }
            listOf(keptSecret)
        }
        closeTarget = redactor.register { listOf(closedSecret) }
        assertFalse(closedSecret in redactor.redactModelPayload(closedSecret))
        assertEquals(2, redactor.supplierCount())

        // Forces close() while refresh() holds mutex (tryLock() == false) -> must not throw or resurrect
        triggerClose = true
        redactor.refresh()
        assertEquals(1, redactor.supplierCount())
        assertTrue(closedSecret in redactor.redactModelPayload(closedSecret))
        assertFalse(keptSecret in redactor.redactModelPayload(keptSecret))

        // Second refresh must still never resurrect the closed supplier
        redactor.refresh()
        assertEquals(1, redactor.supplierCount())
        assertTrue(closedSecret in redactor.redactModelPayload(closedSecret))
        keptHandle.close()
        assertEquals(0, redactor.supplierCount())
    }

    @Test
    fun projectorClearsOpenApprovalsAndQuestionsWhenTurnFinishes() = runTest {
        val store = MemorySessionStore()
        val redactor = RecordRedactor()
        val coordinator = TreeCoordinator(store, redactor, backgroundScope, nowMillis = { 5000L })
        val dir = SessionDirectory(coordinator)
        val created = dir.createSession(SessionOptions(sessionId = SessionId("s-term-clear")))
        val sid = created.id
        val stream = StreamId.forSession(sid)
        val tid = TurnId("t-abort")
        val events = listOf(
            KernelEvent.TurnStarted(tid, "sp1", "unlock doors"),
            KernelEvent.ApprovalAsked(tid, "a1", "c1", "unlock", "{}", "car", "confirm", "dig-1"),
            KernelEvent.QuestionAsked(tid, "q1", "Which door?", listOf("front", "all")),
            KernelEvent.TurnFinished(tid, "sp1", TurnStatus.INTERRUPTED, ""),
        ).map { SessionEventCodec.encode(stream, it, turnId = tid, spanId = "sp1", recordedAtEpochMillis = 5001L, redactor = redactor) }
        assertIs<CommitResult.Committed>(coordinator.commit(TreeId(sid.value), TreeCommitRequest(OperationId("abort"), events = events)))

        val proj = dir.project(sid)
        assertEquals(SessionStatus.IDLE, proj.summary.status)
        assertTrue(proj.openApprovals.isEmpty())
        assertTrue(proj.pendingRequests.isEmpty())
        coordinator.quiesceAll()
    }
}

private class PartialPageSessionStore(private val delegate: SessionStore) : SessionStore by delegate {
    override suspend fun listSessions(query: StoreSessionQuery): StoreSessionPage =
        delegate.listSessions(query).copy(partial = true)
}
