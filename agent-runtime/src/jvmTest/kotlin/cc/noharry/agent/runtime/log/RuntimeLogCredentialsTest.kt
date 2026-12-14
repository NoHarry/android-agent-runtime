@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.FactInput
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.ThreadScriptModel
import cc.noharry.agent.runtime.registerLogCredentials
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeLogCredentialsTest {
    @Test fun aHotRegisteredCredentialProtectsTheVeryNextAppendWithoutWaitingForRefresh() = runBlocking {
        val runtime = AgentRuntimeBuilder.create().inMemory().model(ThreadScriptModel(emptyList())).build()
        try {
            runtime.hostLog.appendFact(fact("before", "ordinary words"))
            val registration = runtime.registerLogCredentials { listOf(VALUE) }
            runtime.hostLog.appendFact(fact("immediate", VALUE))
            assertEquals("[redacted]", text(runtime.hostLog.events().last().payload as SessionEventPayload.Fact))
            registration.close()
            runtime.hostLog.appendFact(fact("after", VALUE))
            assertEquals(VALUE, text(runtime.hostLog.events().last().payload as SessionEventPayload.Fact))
        } finally { runtime.closeAndJoin() }
    }

    @Test fun closingThePluginRegistrationCannotRemoveAnExistingRuntimeCredentialLease() = runBlocking {
        val root = Files.createTempDirectory("credential-leases-").toFile()
        val store = AgentRuntimeBuilder.create().model(ThreadScriptModel(emptyList())).storage(root).storageDriver(JdbcLogStorage.Factory()).build()
        val registration = store.registerLogCredentials { listOf(VALUE) }
        val running = AgentRuntimeBuilder.create().model(ThreadScriptModel(emptyList())).storage(root).storageDriver(JdbcLogStorage.Factory())
            .redact { listOf(VALUE) }.build()
        try {
            registration.close()
            store.hostLog.appendFact(fact("late", VALUE))
            assertEquals("[redacted]", text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
            running.closeAndJoin()
            store.hostLog.appendFact(fact("released", VALUE))
            assertEquals(VALUE, text(store.hostLog.events().last().payload as SessionEventPayload.Fact))
        } finally { registration.close(); running.closeAndJoin(); store.closeAndJoin(); root.deleteRecursively() }
    }

    private fun fact(kind: String, value: String) = FactInput("probe", kind, SessionJson.Object(mapOf("text" to SessionJson.Text(value))))
    private fun text(fact: SessionEventPayload.Fact) = ((fact.body as SessionJson.Object).values["text"] as SessionJson.Text).value
    private companion object { const val VALUE = "credential-example-value" }
}
