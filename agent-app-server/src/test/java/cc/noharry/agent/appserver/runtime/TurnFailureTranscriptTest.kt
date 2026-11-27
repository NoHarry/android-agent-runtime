@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.TranscriptProjection
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TurnFailureTranscriptTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun runtimeErrorHasTheSameRowLiveReconciledAndReloaded() = runBlocking {
        checkError("Runtime: NoClassDefFoundError: fixture", NoClassDefFoundError("fixture"))
    }

    @Test fun providerErrorHasTheSameRowLiveReconciledAndReloaded() = runBlocking {
        val error = ModelClientException(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED, false, "Fixture provider failed.")
        checkError("PROVIDER_TRANSPORT_FAILED: Fixture provider failed.", error)
    }

    @Test fun aFailedDiagnosticsReadStillPublishesTheDurableErrorRow() = runBlocking {
        val failed = AtomicBoolean()
        checkError("Runtime: NoClassDefFoundError: fixture", NoClassDefFoundError("fixture")) { runtime ->
            failFirstFinishQuery(runtime, failed)
        }
        assertTrue("The failed turn must exercise the injected diagnostics failure.", failed.get())
    }

    private fun failFirstFinishQuery(runtime: AgentRuntime, failed: AtomicBoolean) {
        val diagnostics = runtime.diagnostics
        val faulty = object : RuntimeDiagnostics by diagnostics {
            override suspend fun querySessionEvents(query: SessionEventQuery): List<SessionEvent> {
                val finish = query.threadId == THREAD && query.turnId == TURN && query.types == setOf(SessionEventType.RUN_FINISHED)
                if (finish && failed.compareAndSet(false, true)) throw IOException("Fixture diagnostics read failed.")
                return diagnostics.querySessionEvents(query)
            }
        }
        // Keep the real runtime so projection reads and the public view still use the actual log.
        runtime.javaClass.getDeclaredField("diagnostics").apply { isAccessible = true }.set(runtime, faulty)
    }

    private suspend fun checkError(text: String, error: Throwable, configure: (AgentRuntime) -> Unit = {}) {
        val root = temporary.newFolder()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = throw error
        }
        val runtime = storeBuilder(root).model(model).build()
        val live = RuntimeMultiSessionHarness().use { harness ->
            try {
                configure(runtime)
                runtime.startThread(ThreadOptions(threadId = THREAD))
                val request = RuntimeTurnRequest(TURN, THREAD, "Exercise a failed turn.")
                val admission = harness.onUi {
                    harness.coordinator.adoptActiveSessionId(THREAD)
                    harness.runner.startPreparedRun(
                        THREAD, request, runtime, ActiveRunResources({}, {}), multiSessionRecorders(request),
                    )
                }
                assertEquals(StartRunAdmission.STARTED, admission)
                assertTrue("The turn never completed.", awaitUntil { harness.awaitFinishedSnapshot(THREAD) })
                checkRows(harness, root, text)
            } finally {
                runtime.closeAndJoin()
            }
        }
        assertEquals(live, readError(root))
    }

    private suspend fun checkRows(harness: RuntimeMultiSessionHarness, root: File, text: String): ConversationItem.MessageItem {
        // The runner's transcript has no feed, so this row can only come from the live event.
        val live = harness.onUi { errorRow(harness.transcript.snapshot()) }
        val store = AppConversations(root, create = { storeBuilder(root).buildStore() })
        try {
            val snapshot = store.transcript(THREAD)
            val durable = errorRow(snapshot.items)
            assertEquals(text, durable.content)
            assertEquals(TURN, durable.turnId)
            assertTrue(durable.id >= 0 && durable.at != null)
            assertEquals(durable, live)
            val projection = store.read(THREAD, TranscriptProjection)
            val publicView = store.publicView()
            val reconciled = harness.onUi {
                harness.transcript.reconcile(snapshot, projection, publicView)
                errorRow(harness.transcript.snapshot())
            }
            assertEquals(live, reconciled)
            return live
        } finally {
            store.closeAndJoin()
        }
    }

    private suspend fun readError(root: File): ConversationItem.MessageItem {
        val reopened = AppConversations(root, create = { storeBuilder(root).buildStore() })
        return try { errorRow(reopened.transcript(THREAD).items) } finally { reopened.closeAndJoin() }
    }

    private fun storeBuilder(root: File) = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection)

    private fun errorRow(rows: List<ConversationItem>) =
        rows.filterIsInstance<ConversationItem.MessageItem>().single { it.role == TranscriptRole.ERROR }

    private companion object {
        const val THREAD = "failure-thread"
        const val TURN = "failure-turn"
    }
}
