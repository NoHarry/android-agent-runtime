@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ItemRemoved
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.client.after
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.runtime.RuntimeSession
import cc.noharry.agent.appserver.session.LoadedTranscripts
import cc.noharry.agent.appserver.session.PublicTranscriptPage
import cc.noharry.agent.appserver.session.TranscriptState
import cc.noharry.agent.appserver.session.TranscriptStore
import cc.noharry.agent.appserver.session.sdkTranscriptId
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class OutputInvalidationRemovalTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.Main)
    private val clients = mutableListOf<ServerClient>()

    @Before fun resetBefore() = AppServerTesting.reset()

    @After fun tearDown() {
        try {
            onMain { RuntimeSession.stopAllRuns().join() }
            clients.forEach { runCatching { onMain { it.close() } } }
            clients.clear()
        } finally {
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    @Test
    fun invalidatedPositiveSdkRowsEmitItemRemovedToForegroundAndFollowedWithoutBreakingTrimming() {
        val focusStore = TranscriptStore()
        val transcripts = LoadedTranscripts(focusStore)
        val backgroundStore = transcripts.load(BACKGROUND) { emptyList() }
        val trimmedRow = ConversationItem.MessageItem(1L, TranscriptRole.STATUS, "older paged row")
        focusStore.replaceAll(listOf(trimmedRow))
        backgroundStore.replaceAll(listOf(trimmedRow))

        val publisher = StatePublisher()
        var foregroundClient = snapshotState(focusStore, transcripts)
        var followerClient = foregroundClient
        publisher.publish(foregroundClient)

        recordFailedAttempt(focusStore, "12.1", "Provisional fg")
        recordFailedAttempt(backgroundStore, "12.1", "Provisional bg")
        val rowId = sdkTranscriptId("12.1")
        assertTrue(rowId > 0L)

        val provisionalPub = publisher.publish(snapshotState(focusStore, transcripts))
        foregroundClient = applyForClient(foregroundClient, provisionalPub, emptySet())
        followerClient = applyForClient(followerClient, provisionalPub, setOf(BACKGROUND))
        assertTrue(foregroundClient.items.any { it.id == rowId })
        assertTrue(followerClient.threads.getValue(BACKGROUND).any { it.id == rowId })

        val invalidationPub = publishInvalidationWithWindowTrim(publisher, focusStore, backgroundStore, transcripts, trimmedRow.id)
        assertEquals(
            listOf(null to ItemRemoved(FOREGROUND, rowId), BACKGROUND to ItemRemoved(BACKGROUND, rowId)),
            removedItemEvents(invalidationPub),
        )
        foregroundClient = applyForClient(foregroundClient, invalidationPub, emptySet())
        followerClient = applyForClient(followerClient, invalidationPub, setOf(BACKGROUND))

        recordCompletedAttempt(focusStore, "15.1", "Clean fg retry")
        recordCompletedAttempt(backgroundStore, "15.1", "Clean bg retry")
        val retryPub = publisher.publish(snapshotState(focusStore, transcripts))
        foregroundClient = applyForClient(foregroundClient, retryPub, emptySet())
        followerClient = applyForClient(followerClient, retryPub, setOf(BACKGROUND))

        assertEquals(listOf("older paged row", "Clean fg retry"), messageContents(foregroundClient.items))
        assertEquals(listOf("older paged row", "Clean bg retry"), messageContents(followerClient.threads.getValue(BACKGROUND)))
    }

    @Test
    fun reconciledOutFailedRowStillEmitsItemRemovedWhenOutputInvalidatedArrives() {
        val store = TranscriptStore()
        val publisher = StatePublisher()
        var client = ServerState(activeSessionId = FOREGROUND)
        publisher.publish(client)

        recordFailedAttempt(store, "12.1", "Provisional text")
        val rowId = sdkTranscriptId("12.1")
        client = applyForClient(client, publisher.publish(ServerState(activeSessionId = FOREGROUND, items = store.snapshot())), emptySet())
        assertTrue(client.items.any { it.id == rowId })

        // Delayed log snapshot drops unpersisted FAILED row before OutputInvalidated arrives.
        store.reconcile(ThreadSnapshot(FOREGROUND, emptyList()), TranscriptState(threadId = FOREGROUND))
        client = applyForClient(client, publisher.publish(ServerState(activeSessionId = FOREGROUND, items = store.snapshot())), emptySet())
        assertTrue("Non-invalidated positive row drop stays on client until explicit invalidation", client.items.any { it.id == rowId })

        store.recordThreadEvent(ThreadEvent.OutputInvalidated("turn-1", "r1-a1", listOf("12.1"), "PROVIDER_TRANSPORT_FAILED"), MODE)
        val removed = mapOf(FOREGROUND to store.drainInvalidatedItemIds())
        val pub = publisher.publish(ServerState(activeSessionId = FOREGROUND, items = store.snapshot()), removed)
        client = applyForClient(client, pub, emptySet())
        assertTrue(client.items.none { it.id == rowId })
    }

    @Test
    fun staleRefreshAfterInvalidationCannotSuppressRemovalOrRestoreThePublishedRow() {
        val store = TranscriptStore()
        val publisher = StatePublisher()
        val rowId = sdkTranscriptId("12.1")
        recordFailedAttempt(store, "12.1", "discarded")
        val stale = ThreadSnapshot(FOREGROUND, store.snapshot())
        var client = ServerState(activeSessionId = FOREGROUND, items = stale.items)
        publisher.publish(client)
        assertTrue(client.items.any { it.id == rowId })

        store.recordThreadEvent(ThreadEvent.OutputInvalidated("turn-1", "r1-a1", listOf("12.1"), "retry"), MODE)
        store.reconcile(stale, TranscriptState(threadId = FOREGROUND))
        val removals = mapOf(FOREGROUND to store.drainInvalidatedItemIds())
        val publication = publisher.publish(client.copy(items = store.snapshot()), removals)
        assertEquals(listOf(null to ItemRemoved(FOREGROUND, rowId)), removedItemEvents(publication))
        client = applyForClient(client, publication, emptySet())
        assertTrue(client.items.none { it.id == rowId })

        // A second old page can arrive after the publisher has drained its notifications.
        val cached = store.reconcilePublic(PublicTranscriptPage(stale, store.currentView()), TranscriptState(threadId = FOREGROUND))
        assertTrue(cached.snapshot.items.none { it.id == rowId })
        LoadedTranscripts(store).select(FOREGROUND, FOREGROUND, keepPrevious = false) { stale.items }
        recordFailedAttempt(store, "12.1", "delayed update")
        val refresh = publisher.publish(client.copy(items = store.snapshot()))
        assertTrue(store.drainInvalidatedItemIds().isEmpty())
        assertTrue(store.snapshot().none { it.id == rowId })
        assertTrue(applyForClient(client, refresh, emptySet()).items.none { it.id == rowId })
    }

    @Test
    fun endToEndAppServerRetryRemovesDiscardedPositiveRowForForegroundAndFollowedClients() {
        val provisionalSeen = CompletableDeferred<Unit>()
        val allowRetry = CompletableDeferred<Unit>()
        val model = FlakyStreamingModel(provisionalSeen, allowRetry)
        AppServer.install(
            app,
            AppServerConfig(name = "invalidation-e2e", simulatedModel = { model }, simulatedBackend = true),
        )
        val foreground = connectClient("fg")
        val follower = connectClient("follow")
        val fgRemoved = recordRemoved(foreground)
        val followRemoved = recordRemoved(follower)

        val runThread = foreground.state.value.activeSessionId
        onMain { follower.follow(runThread) }
        onMain { foreground.request(ClientRequests.TURN_START, TurnStartParams("retry please")) }
        onMain {
            foreground.state.first { state ->
                state.items.filterIsInstance<ConversationItem.MessageItem>().any { "Provisional attempt 1" in it.content }
            }
            follower.state.first { state ->
                state.threads[runThread].orEmpty().filterIsInstance<ConversationItem.MessageItem>().any { "Provisional attempt 1" in it.content }
            }
        }
        val provisionalId = foreground.state.value.items
            .filterIsInstance<ConversationItem.MessageItem>()
            .first { "Provisional attempt 1" in it.content }.id
        assertTrue("SDK streaming row uses positive transcript id", provisionalId > 0L)

        allowRetry.complete(Unit)
        onMain {
            foreground.state.first { !it.isRunning && it.items.filterIsInstance<ConversationItem.MessageItem>().any { m -> m.final && m.content == "Clean retry answer" } }
            follower.state.first { !it.isRunning && it.threads[runThread].orEmpty().filterIsInstance<ConversationItem.MessageItem>().any { m -> m.final && m.content == "Clean retry answer" } }
        }

        assertTrue(fgRemoved.any { it.threadId == runThread && it.itemId == provisionalId })
        assertTrue(followRemoved.any { it.threadId == runThread && it.itemId == provisionalId })
        assertFalse(messageContents(foreground.state.value.items).any { "Provisional attempt 1" in it })
        assertFalse(messageContents(follower.state.value.threads.getValue(runThread)).any { "Provisional attempt 1" in it })
        assertTrue(messageContents(foreground.state.value.items).any { it == "Clean retry answer" })
        assertTrue(messageContents(follower.state.value.threads.getValue(runThread)).any { it == "Clean retry answer" })
    }

    @Test
    fun endToEndBackgroundFollowedThreadRetryRemovesDiscardedPositiveRow() {
        val provisionalSeen = CompletableDeferred<Unit>()
        val allowRetry = CompletableDeferred<Unit>()
        AppServer.install(
            app,
            AppServerConfig(name = "invalidation-bg-e2e", simulatedModel = { FlakyStreamingModel(provisionalSeen, allowRetry) }, simulatedBackend = true),
        )
        val foreground = connectClient("fg")
        val follower = connectClient("follow")
        val followRemoved = recordRemoved(follower)

        val runThread = foreground.state.value.activeSessionId
        onMain { follower.follow(runThread) }
        onMain { foreground.request(ClientRequests.TURN_START, TurnStartParams("retry in background")) }
        onMain {
            follower.state.first { state ->
                state.threads[runThread].orEmpty().filterIsInstance<ConversationItem.MessageItem>().any { "Provisional attempt 1" in it.content }
            }
        }
        val provisionalId = follower.state.value.threads.getValue(runThread)
            .filterIsInstance<ConversationItem.MessageItem>()
            .first { "Provisional attempt 1" in it.content }.id
        assertTrue(provisionalId > 0L)

        // Move foreground focus to a new conversation so runThread continues purely as a followed background thread.
        onMain { foreground.request(ClientRequests.THREAD_START, Empty) }
        onMain { foreground.state.first { it.activeSessionId != runThread } }
        allowRetry.complete(Unit)

        onMain {
            follower.state.first { state ->
                runThread !in state.runningThreads && state.threads[runThread].orEmpty()
                    .filterIsInstance<ConversationItem.MessageItem>()
                    .any { it.final && it.content == "Clean retry answer" }
            }
        }
        assertTrue(followRemoved.any { it.threadId == runThread && it.itemId == provisionalId })
        assertFalse(messageContents(follower.state.value.threads.getValue(runThread)).any { "Provisional attempt 1" in it })
        assertTrue(messageContents(follower.state.value.threads.getValue(runThread)).any { it == "Clean retry answer" })
    }

    private fun publishInvalidationWithWindowTrim(
        publisher: StatePublisher,
        focusStore: TranscriptStore,
        backgroundStore: TranscriptStore,
        transcripts: LoadedTranscripts,
        trimmedRowId: Long,
    ): Publication {
        val event = ThreadEvent.OutputInvalidated("turn-1", "r1-a1", listOf("12.1"), "PROVIDER_TRANSPORT_FAILED")
        focusStore.recordThreadEvent(event, MODE)
        backgroundStore.recordThreadEvent(event, MODE)
        val removed = transcripts.drainInvalidatedItemIds(FOREGROUND)
        val trimmedState = snapshotState(focusStore, transcripts).let { state ->
            state.copy(
                items = state.items.filterNot { it.id == trimmedRowId },
                threads = state.threads.mapValues { (_, rows) -> rows.filterNot { it.id == trimmedRowId } },
            )
        }
        return publisher.publish(trimmedState, removed)
    }

    private fun removedItemEvents(pub: Publication): List<Pair<String?, ItemRemoved>> =
        pub.notifications
            .filter { it.notification.method == ServerNotifications.ITEM_REMOVED.name }
            .map { it.thread to it.notification.paramsOf(ServerNotifications.ITEM_REMOVED) }

    private fun recordRemoved(client: ServerClient): List<ItemRemoved> {
        val seen = CopyOnWriteArrayList<ItemRemoved>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.notifications.collect { note ->
                if (note.method == ServerNotifications.ITEM_REMOVED.name) seen += note.paramsOf(ServerNotifications.ITEM_REMOVED)
            }
        }
        return seen
    }

    private fun connectClient(name: String): ServerClient =
        ServerClient(AppServer.connect(app), ClientInfo(name), scope = scope).also { client ->
            clients += client
            onMain { client.connect() }
        }

    private fun snapshotState(focusStore: TranscriptStore, transcripts: LoadedTranscripts): ServerState = ServerState(
        activeSessionId = FOREGROUND,
        sessions = listOf(SessionSummary(FOREGROUND, "fg", 1L, 1, ""), SessionSummary(BACKGROUND, "bg", 1L, 1, "")),
        items = focusStore.snapshot(),
        threads = transcripts.snapshots(),
    )

    private fun recordFailedAttempt(store: TranscriptStore, itemId: String, text: String) {
        val item = ThreadItem.AgentMessage(itemId, "turn-1", "")
        store.recordThreadEvent(ThreadEvent.ItemStarted(item), MODE)
        store.recordThreadEvent(ThreadEvent.ItemDelta(itemId, text, attemptId = "r1-a1"), MODE)
        store.recordThreadEvent(ThreadEvent.ItemCompleted(item.copy(text = text, status = ItemStatus.FAILED)), MODE)
    }

    private fun recordCompletedAttempt(store: TranscriptStore, itemId: String, text: String) {
        val item = ThreadItem.AgentMessage(itemId, "turn-1", "")
        store.recordThreadEvent(ThreadEvent.ItemStarted(item), MODE)
        store.recordThreadEvent(ThreadEvent.ItemDelta(itemId, text, attemptId = "r1-a2"), MODE)
        store.recordThreadEvent(ThreadEvent.ItemCompleted(item.copy(text = text, phase = MessagePhase.FINAL, status = ItemStatus.COMPLETED)), MODE)
    }

    private fun applyForClient(state: ServerState, pub: Publication, following: Set<String>): ServerState =
        pub.notifications
            .filter { it.thread == null || it.thread in following }
            .fold(state) { current, outgoing -> current.after(outgoing.notification) }

    private fun messageContents(items: List<ConversationItem>): List<String> =
        items.filterIsInstance<ConversationItem.MessageItem>().map { it.content }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private class FlakyStreamingModel(
        private val provisionalSeen: CompletableDeferred<Unit>,
        private val allowRetry: CompletableDeferred<Unit>,
    ) : ModelClient {
        private val calls = AtomicInteger(0)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            if (calls.incrementAndGet() == 1) {
                emit(ModelEvent.TextDelta("Provisional attempt 1"))
                provisionalSeen.complete(Unit)
                allowRetry.await()
                throw ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, recoverable = true, message = "dropped")
            }
            emit(ModelEvent.TextDelta("Clean retry answer"))
            emit(ModelEvent.Completed)
        }
    }

    private companion object {
        const val FOREGROUND = "t1"
        const val BACKGROUND = "t2"
        val MODE = ConfirmationMode.ASK_EVERY_TIME
        const val WAIT_MS = 25_000L
        const val IDLE_MS = 5L
    }
}
