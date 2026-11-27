package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.SessionSummary
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** P5: the list's rows are redacted once per change of a row, not at every state build. */
class PublicRowsTest {
    private val rows = (1..300).map { SessionSummary("s$it", "title $it", it.toLong(), 7, "summary $it ".repeat(100)) }

    @get:Rule val temporary = TemporaryFolder()

    /** A view each turn makes anew, equal to the last (as a bound reference to the same store's view is). */
    private data class View(val store: Int, val count: AtomicInteger) : (String) -> String {
        override fun invoke(text: String): String { count.incrementAndGet(); return text }
    }

    @Test fun anEqualViewHandedAtEachTurnKeepsTheRowsRedactedBefore() {
        val coordinator = SessionCoordinator(TranscriptStore())
        val fields = coordinator.javaClass.getDeclaredField("fields").apply { isAccessible = true }.get(coordinator) as SessionFields
        val redactions = AtomicInteger()
        fields.list = ConversationList(rows)
        repeat(10) { fields.publicText = View(1, redactions); coordinator.sessions }
        assertEquals("ten turns, each with a new but equal view, redact the list once (Q3)", 600, redactions.get())
    }

    @Test fun aCredentialRegisteredAfterARowWasRedactedIsRedactedAtTheNextBuild() = kotlinx.coroutines.runBlocking {
        val root = temporary.newFolder()
        val store = AppConversations(root, create = { cc.noharry.agent.runtime.AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).buildStore() })
        try {
            store.open()
            val coordinator = SessionCoordinator(TranscriptStore())
            val fields = coordinator.javaClass.getDeclaredField("fields").apply { isAccessible = true }.get(coordinator) as SessionFields
            fields.conversations = store
            fields.publicText = store.publicView()
            fields.list = ConversationList(listOf(SessionSummary("s1", "key tk-r3d4ct3d-0123", 1, 1, "")))
            assertEquals("key tk-r3d4ct3d-0123", coordinator.sessions.single().title)
            val lease = store.registerCredentials { listOf("tk-r3d4ct3d-0123") }
            try {
                val shown = coordinator.sessions.single().title
                assertEquals("a credential registered later is redacted at the next build: $shown", false, "tk-r3d4ct3d-0123" in shown)
            } finally { lease.close() }
        } finally { store.closeAndJoin() }
    }

    @Test fun aStateBuildRedactsOnlyTheRowsThatChangedSinceTheLast() {
        val coordinator = SessionCoordinator(TranscriptStore())
        val fields = coordinator.javaClass.getDeclaredField("fields").apply { isAccessible = true }.get(coordinator) as SessionFields
        val redactions = AtomicInteger()
        fields.publicText = { text -> redactions.incrementAndGet(); text.replace("secret", "***") }
        fields.list = ConversationList(rows)
        val first = coordinator.sessions
        assertEquals("each row's title and summary once", 600, redactions.get())
        repeat(30) { coordinator.sessions }
        assertEquals("thirty more builds of an unchanged list redact nothing again", 600, redactions.get())
        fields.list = ConversationList(rows.mapIndexed { i, row -> if (i == 0) row.copy(title = "changed") else row })
        val next = coordinator.sessions
        assertEquals("one changed row, redacted again", 602, redactions.get())
        assertEquals("changed", next.first().title)
        assertSame("the others are the same views", first[1], next[1])
    }
}
