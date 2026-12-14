@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.server

import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.spi.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Explicitly load the saved native snapshots before rebinding the still-live plugin projection. No polling. */
class PluginFactsReopenProjectionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aHostFactViewRebindsAfterTheSnapshotOnlyHostWasLoadedByADeduplicatedAppend() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var store = store(root)
        val facts = ServerPluginFacts("notes", scope) { store }
        val other = ServerPluginFacts("other", scope) { store }
        try {
            val view = facts.projection(Counter())
            val seq = facts.append(null, "kept", body(), "stable")
            assertEquals(1, view.host())
            store.closeAndJoin()
            store = store(root)
            assertEquals(seq, facts.append(null, "kept", body(), "stable"))
            assertEquals("The host fact is committed and remains queryable", 1,
                store.hostLog.events().count { it.payload is SessionEventPayload.Fact })
            assertEquals("A late host projection must replay the snapshot-only loaded log", 1, view.host())
            assertEquals(0, other.projection(Counter()).host())
            assertEquals(1, view.host())
        } finally { facts.close(); other.close(); scope.cancel(); store.closeAndJoin() }
    }

    @Test fun aThreadFactViewRebindsAfterItsSnapshotOnlyThreadWasLoadedByAStatusRead() = runBlocking {
        val root = temporary.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var store = store(root)
        val facts = ServerPluginFacts("notes", scope) { store }
        val other = ServerPluginFacts("other", scope) { store }
        try {
            val view = facts.projection(Counter())
            facts.append("one", "kept", body(), "stable")
            assertEquals(1, view.thread("one"))
            store.closeAndJoin()
            store = store(root)
            assertEquals(cc.noharry.agent.ThreadStatus.IDLE, store.status("one"))
            assertEquals("A late thread projection must replay the snapshot-only loaded log", 1, view.thread("one"))
            assertEquals(0, other.projection(Counter()).thread("one"))
            assertEquals(1, view.thread("one"))
        } finally { facts.close(); other.close(); scope.cancel(); store.closeAndJoin() }
    }

    private fun store(root: java.io.File) = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).buildStore() })
    private fun body() = buildJsonObject { put("text", "fixture") }
    private class Counter : LogProjection<Int> {
        override val id = "counter"
        override val version = 1
        override fun initial() = 0
        override fun apply(state: Int, event: SessionEvent) = if (event.payload is SessionEventPayload.Fact) state + 1 else state
        override fun encode(state: Int) = state.toString()
        override fun decode(text: String) = text.toInt()
    }
}
