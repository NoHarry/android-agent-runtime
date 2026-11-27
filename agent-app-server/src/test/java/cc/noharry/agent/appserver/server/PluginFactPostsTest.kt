@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.FactInput
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.*
import org.junit.Test

class PluginFactPostsTest {
    @Test fun aHundredPostsKeepThirtyAndOneDroppedCountWithoutLimitingAnotherLog() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val kept = CopyOnWriteArrayList<Pair<String?, FactInput>>()
        val posts = PluginFactPosts("voice", scope, { thread, fact -> kept += thread to fact }, now = { scheduler.currentTime }, epochMillis = { 100 })
        try {
            repeat(100) { posts.post(null, fact(it)) }
            repeat(30) { posts.post("conversation", fact(it)) }
            withTimeout(10_000) { while (kept.size < 60) delay(1) }
            assertEquals(30, kept.count { it.first == null })
            assertEquals((0..29).toList(), kept.filter { it.first == null }.map { (it.second.body.values["ordinal"] as SessionJson.Number).literal.toInt() })
            scheduler.runCurrent()
            scheduler.advanceTimeBy(60_000); scheduler.runCurrent()
            withTimeout(10_000) { while (kept.none { it.second.kind == "dropped" }) delay(1) }
            val dropped = kept.single { it.second.kind == "dropped" }
            assertNull(dropped.first)
            assertEquals(SessionJson.Number("70"), dropped.second.body.values["count"])
            assertEquals(SessionJson.Number("100"), dropped.second.body.values["sinceMs"])
            posts.post(null, fact(100))
            withTimeout(10_000) { while (kept.count { it.first == null && it.second.kind == "heard" } < 31) delay(1) }
        } finally { posts.close(); scope.cancel() }
    }

    private fun fact(number: Int) = FactInput("voice", "heard", SessionJson.Object(mapOf("ordinal" to SessionJson.Number(number.toString()))), durable = false)
}
