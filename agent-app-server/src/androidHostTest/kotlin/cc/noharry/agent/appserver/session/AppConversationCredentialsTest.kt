@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.FactInput
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppConversationCredentialsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun pendingSourcesAreBoundBeforePreparationAndHotSourcesProtectTheNextAppend() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() },
            prepare = { it.hostLog.appendFact(fact("prepared", FIRST)) })
        val pending = store.registerCredentials { listOf(FIRST) }
        assertFalse(File(root, "log.db").exists())
        try {
            store.open()
            assertEquals("[redacted]", text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
            val hot = store.registerCredentials { listOf(SECOND) }
            store.hostLog.appendFact(fact("immediate", SECOND))
            assertEquals("[redacted]", text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
            hot.close()
            store.hostLog.appendFact(fact("released", SECOND))
            assertEquals(SECOND, text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
        } finally { pending.close(); store.closeAndJoin() }
        assertTrue(runCatching { store.registerCredentials { emptyList() } }.isFailure)
    }

    @Test fun aSourceAddedWhileImportIsPreparingCannotFallBetweenRuntimePublicationAndBinding() = runBlocking {
        val root = temporary.newFolder()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() }, prepare = {
            entered.complete(Unit)
            release.await()
            it.hostLog.appendFact(fact("during-import", SECOND))
        })
        val opening = async { store.open() }
        withTimeout(10_000) { entered.await() }
        val hot = store.registerCredentials { listOf(SECOND) }
        release.complete(Unit)
        try {
            opening.await()
            assertEquals("[redacted]", text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
        } finally { release.complete(Unit); hot.close(); store.closeAndJoin() }
    }

    private fun fact(kind: String, value: String) = FactInput("probe", kind, SessionJson.Object(mapOf("text" to SessionJson.Text(value))))
    private fun text(fact: SessionEventPayload.Fact) = ((fact.body as SessionJson.Object).values["text"] as SessionJson.Text).value
    private companion object {
        const val FIRST = "first-credential-example"
        const val SECOND = "second-credential-example"
    }
}
