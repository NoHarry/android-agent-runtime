package cc.noharry.agent.runtime

import cc.noharry.agent.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Host views preserve personal content and hide credential patterns live and after restart. Pattern filtering does
 * not change the model's input or history; registered credentials also follow the log's section-1.6 policy.
 */
class ThreadStoragePrivacyTest {
    @Test fun restartKeepsPersonalContentAndHidesCredentialPatterns() = runBlocking {
        val root = threadRoot()
        val original = "Contact 13800138000 at lat=31.2304 with Bearer literal-user-text"
        val shown = original.replace("literal-user-text", "[redacted]")
        val model = ThreadScriptModel(listOf(finishEvents(original)))
        threadBuilder(model, root).build().use { runtime ->
            assertEquals(shown, runtime.startThread(ThreadOptions(threadId = "words")).run(original).finalResponse)
            assertEquals(original, model.requests.single().messages.last().content)
        }
        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { runtime ->
            val items = runtime.resumeThread("words").items()
            assertEquals(shown, (items.filterIsInstance<ThreadItem.UserMessage>().single().input.single() as InputPart.Text).text)
            assertEquals(shown, items.filterIsInstance<ThreadItem.AgentMessage>().last { it.phase == MessagePhase.FINAL }.text)
        }
        assertTrue(File(root, "storage").walkTopDown().none { it.isFile && it.parentFile.name == "turns" })
    }
}
