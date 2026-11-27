package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.spi.SessionAttachmentRef
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ThreadAttachmentInputTest {
    @Test fun textAttachmentContentReachesModelAndVisibleItemKeepsReference() = runBlocking {
        val bytes = "Meeting notes: approve the blue design.".toByteArray(Charsets.UTF_8)
        val ref = attachmentRef(bytes, "text/plain")
        val model = ThreadScriptModel(listOf(finishEvents("read")))
        threadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "attached"))
            runtime.putAttachment(thread.id, ref, bytes)
            val result = thread.run(TurnInput.of(InputPart.Attachment(ref)))
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertTrue(model.requests.single().messages.first { it.role == "user" }.content.contains(bytes.toString(Charsets.UTF_8)))
            assertEquals(ref, result.items.filterIsInstance<ThreadItem.UserMessage>().single().input.filterIsInstance<InputPart.Attachment>().single().ref)
        }
    }

    @Test fun imageAttachmentReachesModelAsImage() = runBlocking {
        val bytes = byteArrayOf(1, 2, 3)
        val ref = attachmentRef(bytes, "image/png")
        val model = ThreadScriptModel(listOf(finishEvents("image")))
        threadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "attached"))
            runtime.putAttachment(thread.id, ref, bytes)
            val result = thread.run(TurnInput.of(InputPart.Attachment(ref)))
            assertEquals(TurnStatus.COMPLETED, result.status)
            assertArrayEquals(bytes, model.requests.single().messages.first { it.role == "user" }.images.single().bytes)
        }
    }

    @Test fun missingAttachmentFailsBeforeCallingModel() = runBlocking {
        val model = ThreadScriptModel(emptyList())
        threadBuilder(model).build().use { runtime ->
            val ref = attachmentRef("missing".toByteArray(), "text/plain")
            val result = runtime.startThread().run(TurnInput.of(InputPart.Attachment(ref)))
            assertEquals(cc.noharry.agent.TurnErrorCodes.ATTACHMENT_NOT_FOUND, result.error?.code)
            assertTrue(model.requests.isEmpty())
        }
    }

    @Test fun unsupportedAttachmentFailsBeforeCallingModel() = runBlocking {
        val ref = attachmentRef(byteArrayOf(1), "application/octet-stream")
        val model = ThreadScriptModel(emptyList())
        threadBuilder(model).build().use { runtime ->
            val thread = runtime.startThread(ThreadOptions(threadId = "attached"))
            runtime.putAttachment(thread.id, ref, byteArrayOf(1))
            val result = thread.run(TurnInput.of(InputPart.Attachment(ref)))
            assertEquals(cc.noharry.agent.TurnErrorCodes.ATTACHMENT_MEDIA_UNSUPPORTED, result.error?.code)
            assertTrue(model.requests.isEmpty())
        }
    }
}

private fun attachmentRef(bytes: ByteArray, mediaType: String): SessionAttachmentRef = SessionAttachmentRef(
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) },
    mediaType, bytes.size.toLong(), "input-file",
)

/** Stores [bytes] as a blob of [threadId]'s log, as an attachment is kept since the v2 event log went. */
internal fun AgentRuntime.putAttachment(threadId: String, ref: SessionAttachmentRef, bytes: ByteArray) {
    val log = checkNotNull((this as cc.noharry.agent.runtime.thread.DefaultThreadRuntime).logs.logs.open(threadId))
    assertEquals(ref.sha256, log.putBlob(bytes, ref.mediaType))
}
