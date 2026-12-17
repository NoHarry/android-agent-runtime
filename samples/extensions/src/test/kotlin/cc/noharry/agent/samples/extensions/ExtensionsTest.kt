package cc.noharry.agent.samples.extensions

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionsTest {
    @Test
    fun thePolicyKeepsTheNotesTheModelTriedToClear() = runBlocking<Unit> {
        val transcript = runSample()

        assertTrue(transcript.toString(), "model called save" in transcript)
        assertTrue(transcript.toString(), "refused clear: Deleting notes is not allowed here." in transcript)
        assertTrue(transcript.toString(), "answer: Saved \"buy milk\"; clearing the notes was refused." in transcript)
        assertEquals("notes: [call the dentist, buy milk]", transcript.last())
    }
}
