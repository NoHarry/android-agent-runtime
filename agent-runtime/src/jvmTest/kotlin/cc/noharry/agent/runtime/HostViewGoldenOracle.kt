package cc.noharry.agent.runtime

import java.io.File
import org.junit.Assert.*

/**
 * Compares the independent 0.5 host dumps with the same conversations on the log implementation. Completed events,
 * Started/Updated item contents, result items, pending requests, list/status snapshots and action responses remain
 * exact. Event delivery may interleave only in h17/h18. Serial completions, result items and state snapshots keep
 * their order. All streaming deltas (including model-streamed replies that complete as FINAL) are compared after
 * joining chunks; only tool-synthesized text after `finish`/`ask` (which 0.6 emits directly as completed) is adapted
 * on the 0.5 expected side. Every completed item needs its start in the same collector.
 */
internal object HostViewGoldenOracle {
    fun check(name: String, actual: String, collectorEvents: List<List<String>>? = null) {
        val fixture = File(System.getProperty("user.dir"), "../tools/fixtures/host-view-0.5/$name.txt")
        assertTrue("Missing independent 0.5 golden: $name", fixture.isFile)
        if (name == "h28") assertListCounts(actual)
        if (name == "h19b") assertClosedReadErrorCodes(actual)
        assertEquals("0.5 host contract: $name (see docs/design/log-as-source-detail.md section 9)",
            canonical(name, HostViewMemoryContract.expected(name, fixture.readText()), expected = true),
            canonical(name, actual, collectorEvents = collectorEvents))
    }

    fun canonical(
        name: String,
        source: String,
        expected: Boolean = false,
        collectorEvents: List<List<String>>? = null,
    ): List<String> {
        var text = if (name == "h19b") source.substringBefore("  -- after close") else source
        if (!expected) (collectorEvents ?: listOf(text.lines())).forEach(::assertLifecycle)
        for (value in if (expected) PRIVACY_EXAMPLES else PERSONAL_EXAMPLES) text = text.replace(value, "[R]")
        val transitions = extractTransitions(text, expected)
        val streams = streamSummary(text, expected, transitions.syntheticAgents)
        text = REPLACEMENTS.fold(text) { value, (pattern, replacement) -> pattern.replace(value, replacement) }
        if (name == "h28") text = SCALE.fold(text) { value, (pattern, replacement) -> pattern.replace(value, replacement) }
        val refused = REFUSED.findAll(text).map { it.groupValues[1] }.toSet()
        val normalizeLine: (String) -> String = { line ->
            val replaced = REPLACEMENTS.fold(line) { value, (pattern, replacement) -> pattern.replace(value, replacement) }
            if (name == "h28") SCALE.fold(replaced) { value, (pattern, replacement) -> pattern.replace(value, replacement) } else replaced
        }
        val normalizedStreams = streams.map(normalizeLine)
        val normalizedTurnStarts = transitions.turnStarts.map(normalizeLine).filterNot { omittedScenarioLine(name, it, refused) }
            .let { if (name == "h17" || name == "h18") it.sorted() else it }
        val normalizedStarts = transitions.starts.map(normalizeLine).filterNot { omittedScenarioLine(name, it, refused) }
            .let { if (name == "h17" || name == "h18") it.sorted() else it }
        val normalizedUpdates = transitions.updates.map(normalizeLine).filterNot { omittedScenarioLine(name, it, refused) }
            .let { if (name == "h17" || name == "h18") it.sorted() else it }
        return grouped(name, text.lineSequence().filterNot { omitted(name, it, refused) }.toList(), expected) +
            listOf("TURN_STARTS") + normalizedTurnStarts +
            listOf("STARTS") + normalizedStarts +
            listOf("UPDATES") + normalizedUpdates +
            listOf("STREAMS") + normalizedStreams
    }

    private fun grouped(name: String, lines: List<String>, expected: Boolean): List<String> {
        val events = ArrayList<String>()
        val results = ArrayList<MutableList<String>>()
        val views = ArrayList<String>()
        var result: MutableList<String>? = null
        for (line in lines) {
            when {
                line.startsWith("  E TurnCompleted Result(") -> {
                    result = arrayListOf(line)
                    results += result
                }
                line.startsWith("      ") && result != null -> result += line
                else -> {
                    result = null
                    if (line.startsWith("  E ")) events += line else views += line
                }
            }
        }
        if (name == "h17" || name == "h18") results.sortBy { it.joinToString("\n") }
        if (name == "h18") sortConcurrentListRows(views)
        if (expected) applyRecordedEventBoundaries(name, events)
        val orderedEvents = if (name == "h17" || name == "h18") events.sorted() else events
        return listOf("EVENTS") + orderedEvents + listOf("RESULTS") + results.map { it.joinToString("\n") } + listOf("VIEWS") + views
    }

    /** Translate two exact 0.5 event boundaries to the log's durable receipt and terminal-closure boundaries (D7). */
    private fun applyRecordedEventBoundaries(name: String, events: MutableList<String>) {
        if (name == "h10") {
            val receipt = events.indexOfFirst { "Completed User(" in it && "steer=true" in it }
            val boundary = events.indexOfFirst { "Completed Approval(" in it }
            check(receipt > boundary && boundary >= 0)
            events.add(boundary, events.removeAt(receipt))
        }
        if (name == "h06") {
            val closed = events.indexOfFirst { "Completed Approval(" in it && " CANCELLED " in it }
            check(closed > 0 && "Completed Tool(" in events[closed - 1] && " FAILED " in events[closed - 1])
            events.add(closed - 1, events.removeAt(closed))
        }
    }

    private fun assertLifecycle(lines: List<String>) {
        val hasTurnBoundaries = lines.any { it.startsWith("  E TurnStarted(") || it.startsWith("  E TurnCompleted ") }
        val activeTurns = HashSet<String>()
        val openItems = HashMap<String, String>()
        val openItemTurns = HashMap<String, String>()
        val turnStarted = Regex("^  E TurnStarted\\((\\S+)\\)$")
        val turnCompleted = Regex("^  E TurnCompleted Result\\((\\S+) ")
        val turnFailed = Regex("^  E TurnFailed\\((\\S+) ")
        val itemEvent = Regex("^  E (Started|Updated|Completed) (\\w+)\\(#(\\d+) turn=(\\S+) ")
        val deltaEvent = Regex("^  E Delta\\(#(\\d+) '(.*)'\\)$")
        for (line in lines) {
            turnStarted.find(line)?.let { match ->
                val turn = match.groupValues[1]
                assertTrue("Duplicate TurnStarted($turn): $line", activeTurns.add(turn))
                return@let
            }
            turnCompleted.find(line)?.let { match ->
                val turn = match.groupValues[1]
                assertTrue("TurnCompleted without preceding TurnStarted($turn): $line", activeTurns.remove(turn))
                return@let
            }
            turnFailed.find(line)?.let { match ->
                activeTurns.remove(match.groupValues[1])
                return@let
            }
            deltaEvent.find(line)?.let { match ->
                val id = match.groupValues[1]
                val chunk = match.groupValues[2]
                assertTrue("Empty Delta chunk is invalid: $line", chunk.isNotEmpty())
                assertTrue("Delta arrived when item #$id is not open (before Started or after Completed): $line", id in openItems)
                return@let
            }
            val match = itemEvent.find(line) ?: continue
            assertItemLifecycle(match, line, hasTurnBoundaries, activeTurns, openItems, openItemTurns)
        }
    }

    private fun assertItemLifecycle(
        match: MatchResult,
        line: String,
        hasTurnBoundaries: Boolean,
        activeTurns: Set<String>,
        openItems: MutableMap<String, String>,
        openItemTurns: MutableMap<String, String>,
    ) {
        val action = match.groupValues[1]
        val key = "${match.groupValues[2]}:${match.groupValues[3]}:${match.groupValues[4]}"
        val id = match.groupValues[3]
        val turn = match.groupValues[4]
        when (action) {
            "Started" -> {
                if (hasTurnBoundaries) assertTrue("Item Started outside active turn $turn: $line", turn in activeTurns)
                assertNull("Duplicate Started for item #$id: $line", openItems.put(id, key))
                openItemTurns[id] = turn
            }
            "Updated" -> assertEquals("Updated arrived when item #$id is not open: $line", key, openItems[id])
            "Completed" -> {
                assertEquals("Completed item has no preceding Started: $line", key, openItems.remove(id))
                openItemTurns.remove(id)
            }
        }
    }

    private data class Transitions(
        val turnStarts: List<String>,
        val starts: List<String>,
        val updates: List<String>,
        val syntheticAgents: Set<String>,
    )

    /**
     * Extracts Started and Updated event lines with full content. On the 0.5 expected side only, translates three
     * known 0.5 -> 0.6 transition shapes: (1) tool-synthesized Agent text after `finish`/`ask` starts completed,
     * (2) `by=REMEMBERED` tool approval starts directly with `by=REMEMBERED` without an extra Updated event,
     * (3) policy-denied `CONFIRMATION_DENIED` tools without an approval prompt start directly as DECLINED, and
     * redundant no-op `Updated Question(... async=true ... IN_PROGRESS)` is omitted. Actual output is never adapted.
     */
    private fun extractTransitions(text: String, expected: Boolean): Transitions {
        val lines = text.lines()
        val syntheticAgents = HashSet<String>()
        val completedById = HashMap<String, String>()
        val rememberedTools = HashSet<String>()
        val askedApprovalTurns = HashSet<String>()
        val pendingTerminalByTurn = HashMap<String, Boolean>()
        for (line in lines) {
            TERMINAL_TOOL.find(line)?.let { pendingTerminalByTurn[it.groupValues[1]] = true }
            APPROVAL_STARTED.find(line)?.let { askedApprovalTurns += it.groupValues[1] }
            UPDATED_REMEMBERED.find(line)?.let { rememberedTools += it.groupValues[1] }
            COMPLETED_ITEM.find(line)?.let { match ->
                val kind = match.groupValues[1]
                val id = match.groupValues[2]
                val turn = match.groupValues[3]
                completedById.putIfAbsent(id, line)
                if (kind == "Agent" && pendingTerminalByTurn.remove(turn) == true) {
                    syntheticAgents += id
                } else if (kind != "Tool" && kind != "Question") {
                    pendingTerminalByTurn.remove(turn)
                }
            }
        }
        val turnStarts = ArrayList<String>()
        val starts = ArrayList<String>()
        val updates = ArrayList<String>()
        for (line in lines) {
            when {
                line.startsWith("  E TurnStarted(") -> turnStarts += line
                line.startsWith("  E Started ") -> {
                    val adapted = if (!expected) line else adaptExpectedStart(
                        line, syntheticAgents, completedById, rememberedTools, askedApprovalTurns,
                    )
                    starts += adapted
                }
                line.startsWith("  E Updated ") -> {
                    if (expected && (UPDATED_REMEMBERED.containsMatchIn(line) || UPDATED_ASYNC_QUESTION.containsMatchIn(line))) {
                        continue
                    }
                    updates += line
                }
            }
        }
        return Transitions(turnStarts, starts, updates, syntheticAgents)
    }

    private fun adaptExpectedStart(
        line: String,
        syntheticAgents: Set<String>,
        completedById: Map<String, String>,
        rememberedTools: Set<String>,
        askedApprovalTurns: Set<String>,
    ): String {
        val match = STARTED_ITEM.find(line) ?: return line
        val kind = match.groupValues[1]
        val id = match.groupValues[2]
        val turn = match.groupValues[3]
        if (kind == "Agent" && id in syntheticAgents && "'' COMMENTARY IN_PROGRESS)" in line) {
            completedById[id]?.let { return it.replaceFirst("  E Completed ", "  E Started ") }
        }
        if (kind == "Tool" && id in rememberedTools && " by=null)" in line) {
            return line.replace(" by=null)", " by=REMEMBERED)")
        }
        if (kind == "Tool" && turn !in askedApprovalTurns && " out=null IN_PROGRESS " in line) {
            val completed = completedById[id]
            if (completed != null && "CONFIRMATION_DENIED" in completed && " DECLINED " in completed) {
                return completed.replaceFirst("  E Completed ", "  E Started ")
            }
        }
        return line
    }

    /**
     * Joins all streaming Delta chunks per item, including model-streamed replies that complete as FINAL.
     * On the 0.5 expected side only, excludes synthetic deltas emitted for `finish`/`ask` tool-generated replies
     * (which 0.6 emits directly without deltas). On the actual side, every Delta line is retained so any altered
     * or leaked streaming text fails comparison.
     */
    private fun streamSummary(text: String, expected: Boolean, syntheticAgents: Set<String>): List<String> {
        val completed = Regex("(?m)^  E Completed (Reasoning|Agent)\\(#(\\d+) turn=(\\S+) (.*)$")
            .findAll(text).associate { it.groupValues[2] to "${it.groupValues[3]} ${it.groupValues[1]}" }
        val deltas = linkedMapOf<String, StringBuilder>()
        Regex("(?m)^  E Delta\\(#(\\d+) '(.*)'\\)$").findAll(text).forEach { match ->
            val id = match.groupValues[1]
            if (expected && id in syntheticAgents) return@forEach
            deltas.getOrPut(id) { StringBuilder() }.append(match.groupValues[2])
        }
        return deltas.map { (id, content) -> "${completed[id] ?: "UNKNOWN:$id"} $content" }
    }

    /** h18's independent b/c completions determine updatedAt order; other scenarios retain strict list order. */
    private fun sortConcurrentListRows(views: MutableList<String>) {
        var index = 0
        while (index < views.size) {
            if (!CONCURRENT_LIST_ROW.matches(views[index])) { index++; continue }
            var end = index
            while (end < views.size && CONCURRENT_LIST_ROW.matches(views[end])) end++
            val slots = (index until end).filter { views[it].startsWith("    b ") || views[it].startsWith("    c ") }
            val sorted = slots.map { views[it] }.sorted()
            for (offset in sorted.indices) views[slots[offset]] = sorted[offset]
            index = end
        }
    }

    private fun omitted(name: String, line: String, refused: Set<String>): Boolean =
        TRANSIENT.containsMatchIn(line) || "store " in line || "turn ms first10=" in line || omittedScenarioLine(name, line, refused)

    private fun omittedScenarioLine(name: String, line: String, refused: Set<String>): Boolean = when {
        name == "h20" && CHILD_LIST_ROW.matches(line) -> true // L13's separately asserted independent child thread.
        name == "h15" && "User(# turn=t1 [Text(hello)]" in line -> true // TurnStarted now follows durable input.
        refused.any { "User(# turn=$it " in line } -> true // No item for refusal before the span opens.
        name == "h10" && "item-while-waiting User" in line -> true // Steering appears when logged.
        name == "h32" && listOf("-- item", "-- items THREW", "JSON input:", "files:").any(line::contains) -> true
        else -> false
    }

    private fun assertClosedReadErrorCodes(actual: String) {
        val tail = actual.substringAfter("  -- after close", "")
        val expected = listOf(
            " status=THREW IllegalStateException: STORAGE_FAILED: Runtime is closed",
            "  -- pending THREW IllegalStateException: STORAGE_FAILED: Runtime is closed",
            "  -- items THREW IllegalStateException: STORAGE_FAILED: Runtime is closed",
            "  -- list THREW IllegalStateException: STORAGE_FAILED: Runtime is closed",
        )
        expected.forEach { marker ->
            assertTrue("h19b closed reads must carry STORAGE_FAILED error code (missing '$marker'):\n$tail", tail.contains(marker))
        }
    }

    private fun assertListCounts(text: String) {
        val rows = Regex("(?m)^  (\\d+) round=\\d+ count=(\\d+)").findAll(text).toList()
        assertEquals(6, rows.size)
        rows.forEach { row -> assertEquals(row.groupValues[1], row.groupValues[2]) }
    }

    private val CONCURRENT_LIST_ROW = Regex("    \\S+ (?:IDLE|RUNNING|WAITING_FOR_APPROVAL|WAITING_FOR_ANSWER) created<=updated=.*")
    private val CHILD_LIST_ROW = Regex("    th-sub-1 IDLE created<=updated=true upd=(?:new|same)")
    private val TRANSIENT = Regex("^\\s*E (?:Started|Delta|Updated|TurnStarted)")
    private val TERMINAL_TOOL = Regex("^  E Completed Tool\\(#\\d+ turn=(\\S+) (?:finish|ask) ")
    private val APPROVAL_STARTED = Regex("^  E Started Approval\\(#\\d+ turn=(\\S+) ")
    private val UPDATED_REMEMBERED = Regex("^  E Updated Tool\\(#(\\d+) .* by=REMEMBERED\\)$")
    private val UPDATED_ASYNC_QUESTION = Regex("^  E Updated Question\\(#\\d+ .* async=true .* IN_PROGRESS\\)$")
    private val STARTED_ITEM = Regex("^  E Started (\\w+)\\(#(\\d+) turn=(\\S+) ")
    private val COMPLETED_ITEM = Regex("^  E Completed (\\w+)\\(#(\\d+) turn=(\\S+) ")
    private val REFUSED = Regex("E TurnFailed\\((\\S+) TurnError\\(code=(?:THREAD_BUSY|THREAD_QUEUE_FULL|ATTACHMENT_NOT_FOUND|IMAGE_INPUT_UNSUPPORTED)")
    private val PERSONAL_EXAMPLES = listOf("13812345678", "lat=31.2304")
    private val PRIVACY_EXAMPLES = listOf("Bearer abcdefghijklmnop", "13812345678", "tok-123456789", "api_key=ZZZZZZZZZZ",
        "hunter2", "token=abc123456", "token=abcdef123456", "lat=31.2304")
    private val REPLACEMENTS = listOf(
        Regex("(?:Bearer |api_key=|token=)?\\[redacted\\]") to "[R]",
        Regex("\\[REDACTED_\\w+\\]") to "[R]",
        Regex("0 rounds, 2147483646 tool calls") to "0 rounds, [R] tool calls",
        Regex(" cls=\\w+") to "", Regex("#\\d+") to "#",
        Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}") to "UUID",
        Regex("…\\(\\d+\\)") to "…(N)", Regex("(?m) title=\\S* parent=\\S* outcome=\\S*$") to "",
        Regex(" ms=\\d+") to " ms=N", Regex("maxLag=\\d+") to "maxLag=N",
    )
    private val SCALE = listOf(
        // The benchmark scale is configurable; assertListCounts checks every cold/warm row against its own scale.
        Regex("(?m)^  (?:200|2000|16|32) round=") to "  COUNT round=",
        Regex("count=(?:2000|200|32|16)(?= ms=)") to "count=COUNT",
        Regex("made (?:200|1800|16) ") to "made COUNT ",
    )

}
