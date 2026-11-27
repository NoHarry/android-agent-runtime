@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.runtime.encodeSessionId
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.vfs.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionsVfsSourceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sessionFilesRenderTheCurrentLogAndNeverWriteConversationFiles() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        val vfs = SessionsVfsSource { store }
        try {
            val name = encodeSessionId("one")
            store.record("one", RecordedTurn("first", "answer", "external", turnId = "a"))
            val index = vfs.read("index.json", 0, 100_000) as VfsReadResult.Found
            assertEquals("one", Json.parseToJsonElement(index.text).jsonObject["sessions"]!!.jsonArray.single().jsonObject["sessionId"]!!.jsonPrimitive.content)
            val first = vfs.read("$name/turns.jsonl", 0, 100_000) as VfsReadResult.Found
            assertEquals("a", Json.parseToJsonElement(first.text.trim()).jsonObject["turnId"]!!.jsonPrimitive.content)
            store.record("one", RecordedTurn("next", "second", "external", turnId = "b"))
            val next = vfs.read("$name/turns.jsonl", 0, 100_000) as VfsReadResult.Found
            assertEquals(2, next.text.lineSequence().filter(String::isNotBlank).count())
            val summary = vfs.read("$name/summary.json", 0, 100_000) as VfsReadResult.Found
            assertEquals(2, Json.parseToJsonElement(summary.text).jsonObject["turnCount"]!!.jsonPrimitive.int)
            assertEquals(VfsWriteResult.WriteDenied, vfs.write("$name/turns.jsonl", "changed", VfsWriteMode.OVERWRITE))
            assertFalse(vfs.deleteTree(name))
            assertTrue(root.walkTopDown().none { it.name in setOf("turns.jsonl", "meta.json", "summary.json", "index.json") })
            store.deleteThread("one")
            assertEquals(VfsReadResult.NotFound, vfs.read("$name/summary.json", 0, 1000))
        } finally { store.closeAndJoin() }
    }

    @Test fun byteWindowsAndSearchKeepBoundsAndRejectTraversal() = runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        val vfs = SessionsVfsSource { store }
        try {
            val name = encodeSessionId("one")
            store.record("one", RecordedTurn("first", "answer", "external", turnId = "a"))
            store.record("one", RecordedTurn("second", "reply", "external", turnId = "b"))
            val path = "$name/turns.jsonl"
            val full = vfs.read(path, 0, 100_000) as VfsReadResult.Found
            val chunk = vfs.read(path, 17, 33) as VfsReadResult.Found
            assertEquals(full.text.toByteArray().copyOfRange(17, 50).toString(Charsets.UTF_8), chunk.text)
            assertEquals(full.totalBytes, chunk.totalBytes)
            val found = vfs.search(path, "second", 10, 100_000) as VfsSearchResult.Matches
            assertEquals(2, found.matches.single().line)
            assertEquals(VfsSearchResult.BudgetExceeded, vfs.search(path, "answer", 10, 1))
            assertEquals(VfsReadResult.InvalidPath, vfs.read("../outside", 0, 1000))
            assertEquals(VfsReadResult.NotFound, vfs.read("$name/events.jsonl", 0, 1000))
        } finally { store.closeAndJoin() }
    }
}
