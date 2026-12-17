package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.view.toHtmlArtifactPreview
import cc.noharry.agent.appserver.protocol.view.trajectorySearchHits
import cc.noharry.agent.appserver.protocol.view.trajectorySearchTokens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolHelpersTest {
    @Test
    fun parseUriHandlesHttpsLoopbackIpv6AndRejectsInvalidInputs() {
        val https = assertNotNull(parseUri("HTTPS://api.example.com:8443/v1/images"))
        assertEquals("https", https.scheme)
        assertEquals("api.example.com", https.host)
        assertEquals(8443, https.port)
        assertEquals("/v1/images", https.path)
        assertNull(https.userInfo)
        assertNull(https.query)
        assertNull(https.fragment)

        val ipv6 = assertNotNull(parseUri("http://[::1]:8080/a2a?k=1#frag"))
        assertEquals("[::1]", ipv6.host)
        assertEquals(8080, ipv6.port)
        assertEquals("k=1", ipv6.query)
        assertEquals("frag", ipv6.fragment)

        val creds = assertNotNull(parseUri("https://user:pw@example.com/v1"))
        assertEquals("user:pw", creds.userInfo)

        assertNull(parseUri(""))
        assertNull(parseUri("https://bad host/v1"))
        assertNull(parseUri("https://example.com:99999/v1"))
        assertNull(parseUri("https://example.com:abc/v1"))
        assertNull(parseUri("https://[::1/v1"))
    }

    @Test
    fun imageModelValidationUsesPureKotlinUriParsing() {
        assertNull(ImageModelConfig(enabled = false, baseUrl = "").validationProblem())
        assertNull(ImageModelConfig(enabled = true, baseUrl = "https://img.example.com/v1", model = "img-1", hasApiKey = true).validationProblem())
        assertNull(ImageModelConfig(enabled = true, baseUrl = "http://127.0.0.1:8080/v1", model = "img-1", hasApiKey = true).validationProblem())
        assertEquals(ImageModelProblem.BASE_URL_SCHEME, ImageModelConfig(enabled = true, baseUrl = "http://example.com/v1", model = "m", hasApiKey = true).validationProblem())
        assertEquals(ImageModelProblem.BASE_URL_SCHEME, ImageModelConfig(enabled = true, baseUrl = "https://", model = "m", hasApiKey = true).validationProblem())
        assertEquals(ImageModelProblem.BASE_URL_PARTS, ImageModelConfig(enabled = true, baseUrl = "https://u:p@example.com/v1", model = "m", hasApiKey = true).validationProblem())
        assertEquals(ImageModelProblem.BASE_URL_PARTS, ImageModelConfig(enabled = true, baseUrl = "https://example.com/v1?x=1", model = "m", hasApiKey = true).validationProblem())
        assertEquals(ImageModelProblem.BASE_URL_PARTS, ImageModelConfig(enabled = true, baseUrl = "https://example.com/v1#", model = "m", hasApiKey = true).validationProblem())
    }

    @Test
    fun a2aProfileRoundTripsWithStringEndpoint() {
        val profile = A2aProfile(
            id = "p1",
            label = "Helper",
            moduleId = "direct",
            endpoint = "https://agent.example.com/a2a",
            enabled = true,
            allowLoopbackHttpForDebug = false,
            description = "Handles travel tasks",
        )
        val json = ProtocolJson.encodeToString(A2aProfile.serializer(), profile)
        assertEquals(profile, ProtocolJson.decodeFromString(A2aProfile.serializer(), json))
    }

    @Test
    fun calendarDateHandlesEpochLeapYearsIsoAndDayOfWeek() {
        val epoch = CalendarDate(1970, 1, 1)
        assertEquals(0L, epoch.toEpochDay())
        assertEquals(4, epoch.isoDayOfWeek) // Thursday
        assertEquals(epoch, CalendarDate.fromEpochDay(0L))

        val preEpoch = CalendarDate(1969, 12, 31)
        assertEquals(-1L, preEpoch.toEpochDay())
        assertEquals(3, preEpoch.isoDayOfWeek) // Wednesday
        assertEquals(preEpoch, CalendarDate.fromEpochDay(-1L))

        assertTrue(CalendarDate.isLeapYear(2000))
        assertTrue(CalendarDate.isLeapYear(2024))
        assertFalse(CalendarDate.isLeapYear(1900))
        assertFalse(CalendarDate.isLeapYear(2100))

        val leap = CalendarDate(2024, 2, 29)
        assertEquals(leap, CalendarDate.fromEpochDay(leap.toEpochDay()))
        assertEquals("2024-02-29", leap.toIsoString())
        assertEquals(leap, CalendarDate.parseIso("2024-02-29"))
        assertEquals(CalendarDate(2024, 3, 1), leap.plusDays(1))
        assertNull(CalendarDate.parseIso("2023-02-29"))
        assertNull(CalendarDate.parseIso("not-a-date"))
    }

    @Test
    fun planRepeatComputesNextOccurrenceAcrossOffsetsAndWeekWrap() {
        val offsetPlus8 = UtcOffset.ofHours(8)
        // 2026-01-05 is Monday (ISO 1). 00:00 UTC == 08:00 UTC+8.
        val monday0800Local = CalendarDate(2026, 1, 5).toEpochDay() * 86_400_000L
        val repeat = PlanTrigger.Repeat(minuteOfDay = 8 * 60, days = setOf(1, 3)) // Mon & Wed 08:00
        assertEquals(monday0800Local, repeatAt(repeat, CalendarDate(2026, 1, 5), offsetPlus8))
        // 1 minute before Monday 08:00 -> fires on Monday 08:00.
        assertEquals(monday0800Local, nextRepeat(repeat, monday0800Local - 60_000L, offsetPlus8))
        // Exactly at Monday 08:00 -> strictly after -> Wednesday 08:00 (+2 days).
        val wednesday0800Local = repeatAt(repeat, CalendarDate(2026, 1, 7), offsetPlus8)
        assertEquals(wednesday0800Local, nextRepeat(repeat, monday0800Local, offsetPlus8))
        // Plan.nextDueMillis returns null when paused.
        val plan = Plan("pl-1", "Standup", "Time", null, repeat, enabled = true, createdAtMillis = 0L)
        assertEquals(wednesday0800Local, plan.nextDueMillis(monday0800Local, offsetPlus8))
        assertNull(plan.copy(enabled = false).nextDueMillis(monday0800Local, offsetPlus8))
    }

    @Test
    fun contextUsageFormattingAndUtf8ArtifactBytesArePureKotlin() {
        assertEquals("0", formatContextTokens(0L))
        assertEquals("999", formatContextTokens(999L))
        assertEquals("1,000", formatContextTokens(1_000L))
        assertEquals("128,000", formatContextTokens(128_000L))
        assertEquals("1,200,000", formatContextTokens(1_200_000L))
        assertEquals("-1,234,567", formatContextTokens(-1_234_567L))
        assertEquals("-9,223,372,036,854,775,808", formatContextTokens(Long.MIN_VALUE))

        assertEquals("12.3%", ContextUsage(inputTokens = 123_456L, windowTokens = 1_000_000L).percentText)
        assertEquals("120.0%", ContextUsage(inputTokens = 1_200_000L, windowTokens = 1_000_000L).percentText)
        assertEquals("0.0%", ContextUsage(inputTokens = 0L, windowTokens = 1_000_000L).percentText)

        val html = "<h1>你好</h1>"
        val item = SessionItemDto(
            itemId = "1",
            turnId = "t-1",
            kind = "tool_call",
            status = "COMPLETED",
            tool = "write_file",
            argumentsJson = """{"content":"$html"}""",
            output = """{"ok":true,"path":"/scratch/demo.html"}""",
        )
        val preview = assertNotNull(item.toHtmlArtifactPreview())
        assertEquals(html.encodeToByteArray().size.toLong(), preview.bytes)
        assertEquals(listOf("hello", "world"), trajectorySearchTokens("  HELLO   World "))
        val record = TrajectoryRecord(
            id = TrajectoryRecordId("r1"),
            sessionId = "s1",
            runId = "run1",
            kind = TrajectoryKind.STATUS,
            lane = TrajectoryLane.SYSTEM,
            title = "Hello World",
        )
        assertEquals(listOf(TrajectoryRecordId("r1")), trajectorySearchHits(listOf(TrajectoryRunGroup("s1", "run1", records = listOf(record))), "hello"))
    }

    @Test
    fun parseContextWindowSupportsWholeAndScaledSuffixesWithoutBigDecimal() {
        assertEquals(128_000L, parseContextWindow("128000"))
        assertEquals(128_000L, parseContextWindow("128K"))
        assertEquals(1_000_000L, parseContextWindow("1m"))
        assertEquals(1_500_000L, parseContextWindow(" 1.5M "))
        assertEquals(2_500L, parseContextWindow("2.500k"))
        assertNull(parseContextWindow("0"))
        assertNull(parseContextWindow("-128K"))
        assertNull(parseContextWindow("1.5"))
        assertNull(parseContextWindow("1.2345K"))
        assertNull(parseContextWindow("999999999999999999999M"))
        assertNull(parseContextWindow("K"))
    }
}
