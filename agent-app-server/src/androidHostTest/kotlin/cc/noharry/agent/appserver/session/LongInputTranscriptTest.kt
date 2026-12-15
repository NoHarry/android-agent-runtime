@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.appserver.AppServerPluginApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.runtime.Cues
import cc.noharry.agent.appserver.skills.SkillToolProvider
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.logging.Logger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LongInputTranscriptTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun fullHistoryCueMatchingKeepsWholeWordsMixedScriptsAndPunctuation() {
        val cues = Cues(listOf("日历", "安排"), listOf("calendar", "i don't like"))
        val padding = "old messages ".repeat(6400)
        assertTrue(cues.heardIn(padding + "CALENDAR " + padding))
        assertTrue(cues.heardIn(padding + "I don’t like " + padding))
        assertFalse(cues.heardIn(padding + "calendars " + padding))
        assertFalse(cues.heardIn("中文 " + padding + "calendar"))
        assertTrue(cues.heardIn(padding + "日历"))
        assertTrue(Cues(listOf("XYZ"), listOf("other")).heardIn("aXYZb"))
    }

    @Test fun followingALargeTurnKeepsItsInputAndTheSameBoundedLocalTrace() = runBlocking {
        val input = "User: What time is the appointment?\nAssistant: It starts at 2 pm.\n"
            .repeat(3000).take(160 * 1024 - 9) + "calendar?"
        for (following in listOf(false, true)) exercise(input, following)
    }

    private suspend fun exercise(input: String, following: Boolean) {
        val root = temporary.newFolder()
        val provider = Calendar()
        val runtime = AgentRuntimeBuilder.create().storage(root).model(OfflineModel).projection(TranscriptProjection)
            .tools(SkillToolProvider(provider, emptyList())).runContext("A history batch.").build()
        val store = AppConversations(root, create = {
            AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore()
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val published = CompletableDeferred<Unit>()
        val feed = TranscriptFeed(store, scope, publish = { _, page, _ ->
            if (page.snapshot.items.any { it is ConversationItem.MessageItem && it.content == "Noted." }) published.complete(Unit)
            page
        }, failure = { _, error -> published.completeExceptionally(error) })
        try {
            val thread = runtime.startThread()
            if (following) feed.follow(thread.id)
            assertEquals(TurnStatus.COMPLETED, thread.run(input).status)
            if (following) withTimeout(10_000) { published.await() }
            assertEquals(listOf(input), provider.inputs)
            val projected = store.read(thread.id, TranscriptProjection).turns.single()
            assertEquals(input, projected.userText)
            val args = projected.tools.single { it.toolName == "prefetch_tools" }.argumentsPreview
            assertTrue("inputChars" in args && args.length < 160)
            val query = SessionEventQuery(thread.id, types = setOf(SessionEventType.DIAG))
            val sample = runtime.diagnostics.querySessionEvents(query).map { it.payload }
                .filterIsInstance<SessionEventPayload.Diagnostic>().single { it.kind == "TIMING" }
            val stages = (sample.body as SessionJson.Object).values
            val elapsed = (stages.getValue("firstModelRequestMs") as SessionJson.Number).literal.toLong()
            Logger.getLogger(javaClass.name).info("following=$following firstModelRequestMs=$elapsed")
            assertTrue("following=$following elapsed=$elapsed", elapsed in 0 until 3000)
        } finally {
            feed.closeAndJoin()
            scope.cancel()
            store.closeAndJoin()
            runtime.closeAndJoin()
        }
    }

    private object OfflineModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("done", "finish", """{"response":"Noted.","outcome":"success"}"""), ModelEvent.Completed,
        )
    }

    private class Calendar : ToolProvider, ToolPrefetchProvider {
        override val providerId = "agenda"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        override val remotePrefetchEnabled = false
        val inputs = mutableListOf<String>()
        private val cues = Cues(listOf("日历", "安排"), listOf("calendar"))
        override suspend fun listTools() = listOf(ToolDescriptor("calendar", "Read the calendar", "{}"))
        override fun localToolNames(request: ToolPrefetchRequest): List<String> {
            inputs += request.input
            return if (cues.heardIn(request.input)) listOf("calendar") else emptyList()
        }
        override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace) = error("local only")
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("unused")
    }
}
