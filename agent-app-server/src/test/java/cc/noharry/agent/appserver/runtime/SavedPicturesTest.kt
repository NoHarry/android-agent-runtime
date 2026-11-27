package cc.noharry.agent.appserver.runtime

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The server's store of pictures the screens show: a conversation's folder, read back by reference, deleted with it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SavedPicturesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun picturesLiveInTheirSessionFolderAndGoWithIt() {
        val kept = File(sessionPicturesDir(context, "keep-me"), "img-a-bcde.jpg").also { it.parentFile?.mkdirs(); it.writeText("x") }
        val dropped = File(sessionPicturesDir(context, "drop-me"), "img-b-cdef.jpg").also { it.parentFile?.mkdirs(); it.writeText("x") }
        val reference = "$GENERATED_IMAGES_DIR/${dropped.parentFile!!.name}/${dropped.name}"
        assertEquals(dropped.canonicalFile, generatedImageFile(context, reference))

        assertTrue(deleteSessionGeneratedImages(context, "drop-me"))
        assertFalse(dropped.exists())
        assertTrue(kept.exists())
        assertNull(generatedImageFile(context, reference))
        assertTrue(deleteSessionGeneratedImages(context, "never-drew"))
    }

    @Test
    @OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
    fun hashReferencesReadOnlyTheirThreadsBlobAndDisappearWithTheThread() = kotlinx.coroutines.runBlocking {
        val store = cc.noharry.agent.appserver.session.AppConversationStores.forContext(context)
        val bytes = byteArrayOf(1, 2, 3)
        val blob = store.putBlob("picture-owner", bytes, "image/png")
        store.appendFact("picture-owner", cc.noharry.agent.FactInput("images", "generated",
            cc.noharry.agent.spi.SessionJson.Object(mapOf("sha256" to cc.noharry.agent.spi.SessionJson.Text(blob.sha256)))))
        val reference = "$GENERATED_IMAGES_DIR/${encodeSessionId("picture-owner")}/${blob.sha256}.png"
        try {
            assertArrayEquals(bytes, generatedImageBytes(context, reference))
            val hostBlob = store.hostLog.putBlob(bytes, "image/png")
            store.hostLog.appendFact(cc.noharry.agent.FactInput("a2a", "report",
                cc.noharry.agent.spi.SessionJson.Object(mapOf("sha256" to cc.noharry.agent.spi.SessionJson.Text(hostBlob.sha256)))))
            assertArrayEquals(bytes, generatedImageBytes(context, "$GENERATED_IMAGES_DIR/_host/${hostBlob.sha256}.png"))
            assertNull(generatedImageBytes(context, reference.replace(encodeSessionId("picture-owner"), encodeSessionId("other"))))
            assertFalse(store.logStatus("other").exists)
            store.deleteThread("picture-owner")
            assertNull(generatedImageBytes(context, reference))
        } finally { cc.noharry.agent.appserver.session.AppConversationStores.resetForTests() }
    }

    @Test
    fun referencesOutsideASessionFolderAreRejected() {
        File(context.filesDir, "secret.txt").writeText("x")
        File(context.filesDir, "$GENERATED_IMAGES_DIR/loose.jpg").also { it.parentFile?.mkdirs(); it.writeText("x") }
        assertNull(generatedImageFile(context, "$GENERATED_IMAGES_DIR/abc/../../secret.txt"))
        assertNull(generatedImageFile(context, "$GENERATED_IMAGES_DIR/loose.jpg"))
    }
}
