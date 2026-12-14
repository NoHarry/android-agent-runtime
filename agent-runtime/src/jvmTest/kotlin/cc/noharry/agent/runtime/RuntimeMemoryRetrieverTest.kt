package cc.noharry.agent.runtime
import cc.noharry.agent.spi.reliability.RuntimeCandidateType
import cc.noharry.agent.kernel.core.context.*
import cc.noharry.agent.kernel.core.loop.*
import cc.noharry.agent.kernel.core.memory.*
import cc.noharry.agent.kernel.core.plugin.*
import cc.noharry.agent.kernel.core.state.*
import cc.noharry.agent.kernel.core.tools.*
import cc.noharry.agent.kernel.core.trace.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeMemoryRetrieverTest {
    @Test
    fun scannerMatchesTheOriginalNormalizationAndTokenBoundaries() {
        val samples = listOf(
            "  Wi-Fi!! orderTracking2FA_the-Plan  ", "getURLValue_AND__aB9Dog",
            "物流ABC订单𠀀42日本語かな。한글", "Café ½Ⅻ Καλημέρα ΟΣ İSTANBUL 😄",
            "观察路线图 / routeMap", "!!", "the efficient capability search hints",
        )
        val stops = setOf("a", "and", "capability", "efficient", "hints", "plan", "search", "the")
        for (sample in samples) {
            val normalized = sample.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").lowercase()
                .replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
            val expected = Regex("""\p{IsHan}+|[^\p{IsHan}\s]+""").findAll(normalized).map { it.value }.toSet() - stops
            val topic = MemoryTopic("phrase", setOf(sample))
            assertEquals(if (normalized.isEmpty()) emptySet() else setOf(normalized), topic.strongTerms)
            assertEquals(sample, expected, retrievalProfile(sample, emptyList()).tokens)
            assertEquals(sample, expected, retrievalProfile(sample, listOf(topic)).tokens)
        }
        val route = MemoryTopic("route", setOf("路线", "route map"), excludedPhrases = setOf("路线图", "routeMapDraft"))
        assertTrue(retrievalProfile("路线图 route-map draft", listOf(route)).domains.isEmpty())
        assertEquals(setOf(route), retrievalProfile("路线 route...Map", listOf(route)).domains)
    }

    @Test
    fun dense128KiBInputKeepsMiddleTokensWithAndWithoutTopics() {
        val pad = "the orderTracking! ".repeat(4000)
        val input = (pad.take(65536) + "物流Wi-Fi " + pad).take(128 * 1024)
        val wifi = MemoryTopic("wifi", setOf("Wi-Fi"))
        val started = System.nanoTime()
        val words = retrievalProfile(input, emptyList())
        val withTopic = retrievalProfile(input, listOf(wifi))
        val millis = (System.nanoTime() - started) / 1_000_000
        assertEquals(words.tokens, withTopic.tokens)
        assertTrue(words.tokens.containsAll(listOf("物流", "wi", "fi", "order", "tracking")))
        assertEquals(setOf(wifi), withTopic.domains)
        assertTrue("128 KiB took $millis ms", millis < 1000)
    }

    @Test
    fun unrelatedOrQueryOnlyLessonReturnsNoSelection() {
        val retriever = RuntimeMemoryRetriever()
        val lessons = listOf(
            lesson("query-hvac", "Observed capability set: ac set temperature", RuntimeLessonMode.QUERY_ONLY),
            lesson("prewarm-nav", "Observed capability set: navi key word search"),
            lesson("unknown-domain", "Observed capability set: calculate tax"),
        )

        assertTrue(retriever.retrieve("有点热", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("现在几点", lessons).lessons.isEmpty())
        // Outside the known topics one shared word is not enough.
        assertTrue(retriever.retrieve("what tax applies", lessons).lessons.isEmpty())
    }

    @Test
    fun aRequestOutsideTheKnownTopicsFindsALessonByItsWords() {
        val lessons = listOf(lesson("orders", "Observed capability set: order tracking lookup"))

        val found = RuntimeMemoryRetriever().retrieve("Show the order tracking for 4411", lessons)
        assertEquals(listOf("orders"), found.lessons.map { it.id })
        assertEquals(listOf("order tracking lookup"), found.capabilityQueries)
        assertTrue(RuntimeMemoryRetriever().retrieve("Track my parcel", lessons).lessons.isEmpty())
        // Words every request and tool name has do not tie them.
        val light = listOf(lesson("light", "Observed capability set: turn on light"))
        assertTrue(RuntimeMemoryRetriever().retrieve("turn on the fan", light).lessons.isEmpty())
        // A Chinese request outside the topics is one word: it never matches by words alone.
        assertTrue(RuntimeMemoryRetriever().retrieve("帮我查一下订单物流", lessons).lessons.isEmpty())
    }

    @Test
    fun hostsSupplyTopicsAndDefaultsAreNeutral() {
        val kitchen = MemoryTopic("kitchen", strongTerms = setOf("oven", "kettle"), excludedPhrases = setOf("kettlebell"))
        val retriever = RuntimeMemoryRetriever(topics = listOf(kitchen))
        val lessons = listOf(
            lesson("oven", "Observed capability set: oven preheat"),
            lesson("hvac", "Observed capability set: ac set temperature"),
        )

        assertEquals(listOf("oven"), retriever.retrieve("Preheat the oven please", lessons).lessons.map { it.id })
        assertEquals(listOf("kitchen"), retriever.retrieve("Preheat the oven please", lessons).matches.single().matchedDomains.toList())
        // The runtime's climate topic is not one of this host's.
        assertTrue(retriever.retrieve("有点热", lessons).lessons.isEmpty())
        assertTrue(MemoryTopic.DEFAULTS.isEmpty())
        assertTrue(RuntimeMemoryRetriever().retrieve("有点热", lessons).lessons.isEmpty())
        // A host's terms are read as the request is: "Wi-Fi" in any case, "Oven" as "oven".
        val net = RuntimeMemoryRetriever(topics = listOf(MemoryTopic("Net", strongTerms = setOf("Wi-Fi", "Oven"))))
        val wifi = listOf(lesson("wifi", "Observed capability set: wi fi toggle"))
        assertEquals(listOf("net"), net.retrieve("Turn the WI-FI back on", wifi).matches.single().matchedDomains.toList())
    }

    @Test
    fun relevantPrewarmLessonIsSelectedForChineseRequest() {
        val selection = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS).retrieve(
            requestText = "有点热",
            lessons = listOf(
                lesson("nav", "Observed capability set: navi key word search", confidence = 1f),
                lesson("hvac", "Observed capability set: ac set temperature", confidence = 0.8f),
            ),
        )

        assertEquals(listOf("hvac"), selection.lessons.map { it.id })
        assertEquals(listOf("ac set temperature"), selection.capabilityQueries)
    }

    @Test
    fun retrievalIsBoundedAndAvoidsDuplicateDomainLessons() {
        val selection = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS).retrieve(
            requestText = "导航并播放音乐",
            lessons = listOf(
                lesson("nav-1", "Observed capability set: navi key word search", confidence = 0.8f),
                lesson("nav-2", "Observed capability set: navi calculate route", confidence = 1f),
                lesson("media", "Observed capability set: music play search music"),
            ),
        )

        assertEquals(2, selection.lessons.size)
        assertEquals(1, selection.lessons.count { it.id.startsWith("nav-") })
        assertTrue(selection.lessons.any { it.id == "media" })
    }

    @Test
    fun mixedDomainLessonOnlyPrewarmsQueryRelevantToRequest() {
        val selection = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS).retrieve(
            requestText = "导航去公司",
            lessons = listOf(
                lesson(
                    "mixed",
                    "Observed capability set: navi key word search; music play search music",
                ),
            ),
        )

        assertEquals(listOf("mixed"), selection.lessons.map { it.id })
        assertEquals(listOf("navi key word search"), selection.capabilityQueries)
    }

    @Test
    fun navigationRequestKeepsRelevantQueriesFromBroaderLesson() {
        val selection = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS).retrieve(
            requestText = "navigate to the tower",
            lessons = listOf(
                lesson(
                    "route",
                    "Capability search hints: destination POI, route preference, music playback, command_navi_KeyWordSearch",
                ),
            ),
        )

        assertEquals(listOf("navi key word search"), selection.capabilityQueries)
    }

    @Test
    fun ambiguousChineseCompoundsDoNotTriggerCrossDomainPrewarm() {
        val retriever = RuntimeMemoryRetriever(topics = TEST_MEMORY_TOPICS)
        val lessons = listOf(
            lesson("hvac", "Observed capability set: ac set temperature"),
            lesson("nav", "Observed capability set: navi calculate route"),
            lesson("web", "Observed capability set: web fetch url"),
            lesson("media", "Observed capability set: music play search music"),
        )

        assertTrue(retriever.retrieve("讲个冷笑话", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("评审技术路线", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("解释神经网络", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("温度计使用说明", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("这个服务收费吗", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("暂停当前任务", lessons).lessons.isEmpty())
        assertTrue(retriever.retrieve("项目联系人是谁", lessons).lessons.isEmpty())
        assertEquals(
            listOf("media"),
            retriever.retrieve("播放热门音乐", lessons).lessons.map { it.id },
        )
        assertEquals(
            listOf("media"),
            retriever.retrieve("暂停播放", lessons).lessons.map { it.id },
        )
        assertEquals(
            listOf("nav"),
            retriever.retrieve("高速收费", lessons).lessons.map { it.id },
        )
    }

    private fun lesson(
        id: String,
        content: String,
        mode: RuntimeLessonMode = RuntimeLessonMode.PREWARM_ELIGIBLE,
        confidence: Float = 0.9f,
    ): RuntimeLesson = RuntimeLesson(
        id = id,
        scene = "debug-console",
        type = RuntimeCandidateType.MEMORY,
        content = content,
        confidence = confidence,
        hitCount = 3,
        createdAtEpochMillis = 1L,
        lastValidatedAtEpochMillis = 2L,
        mode = mode,
        evidenceRunKeys = setOf("run-a", "run-b", "run-c"),
    )
}
