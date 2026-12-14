@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import org.junit.Assert.assertThrows
import org.junit.Test

class LogProjectionHarnessTest {
    private val sampleEvents = listOf(
        SessionEvent(threadId = "t1", seq = 0, recordedAtEpochMillis = 1_000L, type = SessionEventType.FACT,
            payload = SessionEventPayload.Fact("demo", "add", "k1", SessionJson.Object(mapOf("v" to SessionJson.Text("a"))))),
        SessionEvent(threadId = "t1", seq = 1, recordedAtEpochMillis = 2_000L, type = SessionEventType.FACT,
            payload = SessionEventPayload.Fact("demo", "add", "k2", SessionJson.Object(mapOf("v" to SessionJson.Text("b"))))),
    )

    @Test fun rejectsInPlaceMutationEvenWithoutSnapshotEncode() {
        val mutating = object : LogProjection<MutableList<String>> {
            override val id = "mutating-no-encode"
            override val version = 1
            override fun initial() = mutableListOf<String>()
            override fun apply(state: MutableList<String>, event: SessionEvent): MutableList<String> {
                if (event.payload is SessionEventPayload.Fact) state.add(event.seq.toString())
                return state
            }
        }
        assertThrows(AssertionError::class.java) {
            LogProjectionHarness.check(mutating, sampleEvents)
        }
    }

    @Test fun rejectsProjectionThatDoesNotIgnoreUnknownEvents() {
        val fragile = object : LogProjection<Int> {
            override val id = "fragile-unknown"
            override val version = 1
            override fun initial() = 0
            override fun apply(state: Int, event: SessionEvent): Int = state + 1
        }
        assertThrows(AssertionError::class.java) {
            LogProjectionHarness.check(fragile, sampleEvents)
        }
    }

    @Test fun acceptsPureImmutableProjectionWithAndWithoutSnapshots() {
        val pure = object : LogProjection<List<Long>> {
            override val id = "pure-list"
            override val version = 1
            override fun initial(): List<Long> = emptyList()
            override fun apply(state: List<Long>, event: SessionEvent): List<Long> =
                if (event.payload is SessionEventPayload.Fact) state + event.seq else state
            override fun encode(state: List<Long>): String = state.joinToString(",")
            override fun decode(text: String): List<Long> = if (text.isEmpty()) emptyList() else text.split(",").map(String::toLong)
        }
        LogProjectionHarness.check(pure, sampleEvents, live = listOf(0L, 1L), snapshots = 2)
    }
}
