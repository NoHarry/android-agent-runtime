@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.*
import cc.noharry.agent.appserver.session.*
import cc.noharry.agent.appserver.server.PluginAdditions
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FollowUpReplyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun anOptionPastTheListPreviewReachesThePluginAndEvidenceAfterReopen() = runBlocking {
        val root = temporary.newFolder()
        fun open() = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        val words = "x".repeat(4095) + "🙂 select option 42"
        val writer = open()
        try {
            writer.record("th", RecordedTurn(words, "which option?", "chat", turnId = "turn"))
        } finally { writer.closeAndJoin() }
        val previousAdditions = AppHost.additions
        val previousCheck = AppHost.replayCheck
        val host = open()
        try {
            val additions = PluginAdditions(inputs = listOf({ _, _, previous ->
                if (previous?.userText == words) "option 42" else null
            }))
            AppHost.install(additions = additions, replayCheck = object : ReplayCheck {
                override fun requiresAction(request: String) = request.endsWith("select option 42")
            })
            val cache = ConversationInputsCache.forTest(host)
            cache.refresh("th")
            assertEquals("x".repeat(4095), cache.readTurns("th").single().userText)
            val (input, previous) = cache.prepareRunInput("th", "yes")
            assertEquals("option 42", input)
            assertEquals(words, previous?.userText)
            val evidence = requireNotNull(host.runEvidence("th", "turn"))
            assertEquals(words.length, evidence.inputLength)
            assertTrue(evidence.requiresBusinessAction)
            val turn = host.read("th", TranscriptProjection).turns.single()
            assertEquals(words, AppSessionJson.decodeTurn(AppSessionJson.encodeTurn(turn))?.userText)
        } finally {
            AppHost.install(additions = previousAdditions, replayCheck = previousCheck)
            host.closeAndJoin()
        }
    }

    @Test fun hostPassesTheReplyUnframedToTheSdk() = runBlocking {
        val cache = ConversationInputsCache.forTest()
        for (text in listOf("要", "确认", "new request", "raw\ninput")) {
            assertEquals(text, cache.prepareRunInput("session", text).first)
        }
    }

    @Test fun anSdkQuestionIsThePreviousVisibleReplyAfterAReopen() = runBlocking {
        val root = temporary.newFolder()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.ToolCall("ask", "ask", """{"question":"Which city?"}"""), ModelEvent.Completed)
        }
        val runtime = AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).model(model).build()
        try {
            val result = runtime.startThread(ThreadOptions(threadId = "session")).run("question", TurnOptions(turnId = "turn"))
            assertEquals(TurnStatus.WAITING_FOR_ANSWER, result.status)
        } finally { runtime.closeAndJoin() }
        val host = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        try {
            val cache = ConversationInputsCache.forTest(host)
            cache.refresh("session")
            assertEquals("WAITING_USER_INPUT", cache.readTurns("session").single().finalStatus)
            val (input, previous) = cache.prepareRunInput("session", "Suzhou")
            assertEquals("Suzhou", input)
            assertEquals("Which city?", previous?.assistantText)
        } finally { host.closeAndJoin() }
    }
}
