package cc.noharry.agent.appserver.trajectory

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryLoadingSnapshotTest {
    @Test fun theLastLoadCanFinishWhileTheSnapshotCopiesItsId() = runBlocking {
        val counted = CountDownLatch(1)
        val resumeCopy = CountDownLatch(1)
        val loading = object : ConcurrentHashMap<String, Long>() {
            override val size: Int
                get() {
                    val count = super.size
                    if (count == 1) {
                        counted.countDown()
                        check(resumeCopy.await(10, TimeUnit.SECONDS))
                    }
                    return count
                }
        }
        val state = TrajectorySessionState("conversation")
        // Pause the keys view between counting and iterating, without changing the map's iteration behavior.
        TrajectorySessionState::class.java.getDeclaredField("loadTokens").apply { isAccessible = true }.set(state, loading)
        val token = state.beginLoad("run-1")
        val snapshot = async(Dispatchers.Default) { state.toSnapshot(0) }
        try {
            assertTrue("the snapshot counted the only unfinished load", counted.await(10, TimeUnit.SECONDS))
            state.endLoad("run-1", token)
        } finally {
            resumeCopy.countDown()
        }
        assertEquals(emptySet<String>(), snapshot.await().loadingRunIds)
    }
}
