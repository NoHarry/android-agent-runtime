package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.FlakyFactory
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.InputPart as LoggedPart
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.records.payload
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.thread.DefaultThreadRuntime
import java.io.File
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Where a thread is kept (`docs/design/log-as-source-detail.md` 1.2, 3.3): its log in the root's database and nothing
 * else; a repeated image is one blob that the items and the model's history share; the list reads its index rows.
 */
class ThreadStorageLayoutTest {
    @Test fun aRepeatedImageIsOneBlobThatItemsAndTheHistoryShare() = runBlocking {
        val root = threadRoot()
        val image = ByteArray(128 * 1024) { (it % 251).toByte() }
        val model = ThreadScriptModel(List(12) { finishEvents("answer") })
        threadBuilder(model, root).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "images"))
            repeat(12) { index ->
                thread.run(TurnInput(listOf(InputPart.Text("image $index"), InputPart.Image(image, "image/png"))), TurnOptions(turnId = "turn-$index"))
            }
            val log = checkNotNull((runtime as DefaultThreadRuntime).logs.logs.open("images"))
            val images = log.records().toList().mapNotNull { it.payload(log.blobSource) as? UserMessageRecord }
                .flatMap { message -> message.parts.filterIsInstance<LoggedPart.Image>().map { it.image.sha256 } }
            assertEquals(12, images.size)
            assertEquals(1, images.toSet().size)
            assertArrayEquals(image, log.readBlob(images.first()))
        }
        threadBuilder(ThreadScriptModel(emptyList()), root).build().use { runtime ->
            val items = runtime.resumeThread("images").items().filterIsInstance<ThreadItem.UserMessage>()
            assertEquals(12, items.size)
            items.forEach { assertArrayEquals(image, it.input.filterIsInstance<InputPart.Image>().single().bytes) }
            assertEquals(listOf("image 0"), (items.first().input.filterIsInstance<InputPart.Text>()).map { it.text })
        }
    }

    /** No conversation file but the log: after a scenario of every kind of turn, the storage root holds the database alone. */
    @Test fun aThreadWritesNothingButItsLog() = runBlocking {
        val root = threadRoot()
        approvalBuilder(root).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "kept"))
            thread.runStreamed("set temperature").collect { event ->
                if (event is ThreadEvent.ItemStarted && event.item is Approval) (event.item as Approval).approve()
            }
            runtime.resumeThread("kept", ThreadOptions(scene = "changed"))
            runtime.startThread(ThreadOptions(threadId = "gone")).run("hello")
            runtime.deleteThread("gone")
            runtime.listThreads()
        }
        // Format 4 keeps the SQLite index/records (`log.db*`), single-writer lock (`writer.lock`), and CAS blob store
        // (`blobs/`). `events/` is legacy v2 until removed, and `cache/` holds rebuildable tool schema cache.
        val files = File(root, "storage").listFiles().orEmpty().map { it.name }.filter { it != "events" && it != "cache" }.toSet()
        assertTrue(files.toString(), files.all { it == "writer.lock" || it == "blobs" || it.startsWith("log.db") })
        val outside = File(root, "storage").walkTopDown().onEnter { it.name != "events" && it.name != "cache" }
        assertTrue(outside.none { it.name.endsWith(".json") })
    }

    /** The list reads its index rows (P5): a thread's records are not read while its row is current. */
    @Test fun listingReadsTheIndexNotTheRecords() = runBlocking {
        val flaky = FlakyFactory(JdbcLogStorage.Factory())
        threadBuilder(ThreadScriptModel(listOf(finishEvents("answer"))), threadRoot()).storageDriver(flaky).build().use { runtime ->
            runtime.startThread(ThreadOptions(threadId = "listed")).run("hello")
            assertEquals(listOf("listed"), runtime.listThreads().map { it.id })
            flaky.failReads = true
            val listed = runtime.listThreads().single()
            assertEquals("listed", listed.id)
            assertEquals(ThreadStatus.IDLE, listed.status)
            flaky.failReads = false
        }
    }
}
