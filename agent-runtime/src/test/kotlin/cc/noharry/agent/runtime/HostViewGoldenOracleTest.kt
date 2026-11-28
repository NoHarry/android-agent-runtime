package cc.noharry.agent.runtime

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The independent oracle must reject ordering/shape regressions, rather than accepting the current projector twice. */
class HostViewGoldenOracleTest {
    @Test fun overlappingCollectorsEachNeedTheirOwnTurnStart() {
        val start = "  E TurnStarted(t3)"
        val end = "  E TurnCompleted Result(t3 COMPLETED 'Slow.' usage=null pending=null error=null)"
        val merged = listOf(start, start, end, end).joinToString("\n")
        val oneCollector = listOf(start, end)
        HostViewGoldenOracle.canonical("h17", merged, collectorEvents = listOf(oneCollector, oneCollector))
        assertThrows(AssertionError::class.java) {
            HostViewGoldenOracle.canonical("h17", merged, collectorEvents = listOf(listOf(start, start, end), listOf(end)))
        }
    }

    @Test fun actualCredentialsCannotBeNormalizedIntoAnAcceptedView() {
        val safe = "  E Started Tool(#1 turn=t1 read IN_PROGRESS)\n" +
            "  E Completed Tool(#1 turn=t1 read out=Bearer [redacted] COMPLETED)"
        val leaked = safe.replace("Bearer [redacted]", "Bearer abcdefghijklmnop")
        assertNotEquals(HostViewGoldenOracle.canonical("h02", safe), HostViewGoldenOracle.canonical("h02", leaked))
        assertEquals(HostViewGoldenOracle.canonical("h02", leaked, expected = true), HostViewGoldenOracle.canonical("h02", safe))
    }

    @Test fun missingStartsAndOrdinaryDeltasAreRejected() {
        val source = "  E Started Reasoning(#1 turn=t1 '' IN_PROGRESS)\n" +
            "  E Delta(#1 'thinking')\n  E Completed Reasoning(#1 turn=t1 'thinking' COMPLETED)"
        assertThrows(AssertionError::class.java) {
            HostViewGoldenOracle.canonical("h02", source.lines().filterNot { "E Started " in it }.joinToString("\n"))
        }
        assertNotEquals(HostViewGoldenOracle.canonical("h02", source),
            HostViewGoldenOracle.canonical("h02", source.lines().filterNot { "E Delta" in it }.joinToString("\n")))
    }

    @Test fun serialCompletedEventsCannotBeReversed() {
        val source = fixture("h02")
        val completed = source.lines().filter { it.startsWith("  E Completed ") }.reversed().iterator()
        val reversed = source.lines().map { if (it.startsWith("  E Completed ")) completed.next() else it }.joinToString("\n")
        assertThrows(AssertionError::class.java) { HostViewGoldenOracle.canonical("h02", reversed) }
    }

    @Test fun asyncQuestionToolOrderingRemainsSignificant() {
        val source = fixture("h13")
        val rows = source.lines().toMutableList()
        val tool = rows.indexOfFirst { it.startsWith("  -- item Tool(") }
        val question = rows.indexOfFirst { it.startsWith("  -- item Question(") }
        val held = rows[tool]; rows[tool] = rows[question]; rows[question] = held
        assertNotEquals(HostViewGoldenOracle.canonical("h13", source), HostViewGoldenOracle.canonical("h13", rows.joinToString("\n")))
    }

    @Test fun serialResultAndStoredItemOrderAreSignificant() {
        for (marker in listOf("      ", "  -- item ")) {
            val source = fixture("h01")
            val lines = source.lines().toMutableList()
            val first = lines.indexOfFirst { it.startsWith(marker + "User(") }
            val last = (first + 1 until lines.size).first { lines[it].startsWith(marker + "Agent(") }
            val held = lines[first]; lines[first] = lines[last]; lines[last] = held
            assertNotEquals(marker, HostViewGoldenOracle.canonical("h01", source), HostViewGoldenOracle.canonical("h01", lines.joinToString("\n")))
        }
    }

    @Test fun blockingQuestionOrderAndContentAreSignificant() {
        val source = fixture("h12")
        val lines = source.lines().toMutableList()
        val tool = lines.indexOfFirst { it.startsWith("      Tool(") }
        val question = lines.indexOfFirst { it.startsWith("      Question(") }
        val held = lines[tool]; lines[tool] = lines[question]; lines[question] = held
        val expected = HostViewGoldenOracle.canonical("h12", source)
        assertNotEquals(expected, HostViewGoldenOracle.canonical("h12", lines.joinToString("\n")))
        assertNotEquals(expected, HostViewGoldenOracle.canonical("h12", source.replace("Which city?", "Different question")))
        assertNotEquals(expected, HostViewGoldenOracle.canonical("h12", source.lines().filterNot { it.startsWith("  -- item Agent(") }.joinToString("\n")))
    }

    @Test fun onlyTheConcurrentBAndCRowsCanExchangePositions() {
        for (name in listOf("h18", "h22")) {
            val source = fixture(name)
            val rows = source.lines().toMutableList()
            val first = if (name == "h18") rows.indexOfFirst { it.startsWith("    b ") }
                else (0 until rows.lastIndex).first { listRow(rows[it]) && listRow(rows[it + 1]) }
            val second = if (name == "h18") (first + 1 until rows.size).first { rows[it].startsWith("    c ") } else first + 1
            val held = rows[first]; rows[first] = rows[second]; rows[second] = held
            val expected = HostViewGoldenOracle.canonical(name, source)
            val actual = HostViewGoldenOracle.canonical(name, rows.joinToString("\n"))
            if (name == "h18") assertEquals(expected, actual) else assertNotEquals(expected, actual)
        }
    }

    @Test fun concurrentNormalizationCannotMoveTheNonConcurrentThread() {
        val source = fixture("h18")
        val rows = source.lines().toMutableList()
        val b = rows.indexOfFirst { it.startsWith("    b ") }
        val a = (b + 1 until rows.size).first { rows[it].startsWith("    a ") }
        val held = rows[b]; rows[b] = rows[a]; rows[a] = held
        assertNotEquals(HostViewGoldenOracle.canonical("h18", source), HostViewGoldenOracle.canonical("h18", rows.joinToString("\n")))
    }

    @Test fun removingUpdatedEventsIsRejected() {
        for (name in listOf("h05", "h07", "h10")) {
            val source = fixture(name)
            val withoutUpdated = source.lines().filterNot { it.startsWith("  E Updated ") }.joinToString("\n")
            assertNotEquals("$name must reject removed Updated events",
                HostViewGoldenOracle.canonical(name, source),
                HostViewGoldenOracle.canonical(name, withoutUpdated))
        }
    }

    @Test fun alteringStartedItemContentIsRejected() {
        val source = fixture("h02")
        val mutated = source.replaceFirst(Regex("(  E Started Tool\\([^\\n]*?args=)\\{"), "$1{\"x\":1,")
        assertNotEquals(source, mutated)
        assertNotEquals(HostViewGoldenOracle.canonical("h02", source), HostViewGoldenOracle.canonical("h02", mutated))
    }

    @Test fun alteringOrLeakingFinalStreamingDeltasIsRejected() {
        val source = fixture("h01")
        val altered = source.replaceFirst(Regex("(  E Delta\\(#\\d+ ')([^']+)"), "$1XX$2")
        val leaked = source.replaceFirst(Regex("(  E Delta\\(#\\d+ ')"), "$1Bearer abcdefghijklmnop ")
        val expected = HostViewGoldenOracle.canonical("h01", source, expected = true)
        assertNotEquals("Altered FINAL streaming delta must be rejected", expected, HostViewGoldenOracle.canonical("h01", altered))
        assertNotEquals("Leaked secret in FINAL streaming delta must be rejected", expected, HostViewGoldenOracle.canonical("h01", leaked))
        val h02 = fixture("h02")
        val noDeltas = h02.lines().filterNot { it.startsWith("  E Delta(") }.joinToString("\n")
        assertNotEquals("Removing all Delta lines in h02 must be rejected",
            HostViewGoldenOracle.canonical("h02", h02, expected = true),
            HostViewGoldenOracle.canonical("h02", noDeltas))
    }

    @Test fun allSevenLifecycleAndOrderingMutationsAreRejected() {
        fun assertRejected(label: String, name: String, mutated: String) {
            val source = fixture(name)
            assertNotEquals("$label must mutate fixture", source, mutated)
            val expected = HostViewGoldenOracle.canonical(name, HostViewMemoryContract.expected(name, source), expected = true)
            val control = HostViewGoldenOracle.canonical(name, source)
            val rejected = try {
                val actual = HostViewGoldenOracle.canonical(name, mutated)
                actual != control && actual != expected
            } catch (_: AssertionError) {
                true
            }
            assertTrue("Oracle must reject mutation $label", rejected)
        }
        fun moveLine(lines: MutableList<String>, from: Int, to: Int) { val l = lines.removeAt(from); lines.add(to, l) }

        val h01 = fixture("h01")
        // A. All TurnStarted events removed.
        assertRejected("A-remove-all-TurnStarted", "h01", h01.lines().filterNot { it.startsWith("  E TurnStarted") }.joinToString("\n"))
        // B. TurnStarted names the wrong turn.
        assertRejected("B-TurnStarted-wrong-turn", "h01", h01.replaceFirst("  E TurnStarted(t1)", "  E TurnStarted(t9)"))
        // C. A delta of a FINAL reply arrives after the item's Completed.
        run {
            val l = h01.lines().toMutableList()
            val d = l.indexOf("  E Delta(#2 'there.')")
            val c = l.indexOfFirst { it.startsWith("  E Completed Agent(#2 ") }
            moveLine(l, d, c)
            assertRejected("C-delta-after-Completed", "h01", l.joinToString("\n"))
        }
        // D. Started Agent moved after its own deltas.
        run {
            val l = h01.lines().toMutableList()
            val s = l.indexOfFirst { it.startsWith("  E Started Agent(#2 ") }
            val c = l.indexOfFirst { it.startsWith("  E Completed Agent(#2 ") }
            moveLine(l, s, c - 1)
            assertRejected("D-Started-after-deltas", "h01", l.joinToString("\n"))
        }
        // E. Started of turn-2 User moved before TurnCompleted of turn 1.
        run {
            val l = h01.lines().toMutableList()
            val s = l.indexOfFirst { it.startsWith("  E Started User(#3 ") }
            val tc = l.indexOfFirst { it.startsWith("  E TurnCompleted Result(t1 ") }
            moveLine(l, s, tc)
            assertRejected("E-Started-moved-into-previous-turn", "h01", l.joinToString("\n"))
        }
        // F. Duplicated / empty delta chunk.
        assertRejected("F-duplicated-delta", "h01", h01.replaceFirst("  E Delta(#2 'there.')", "  E Delta(#2 'there.')\n  E Delta(#2 '')"))
        // G. Updated event moved to turn start (before item Started) in h05.
        run {
            val h05 = fixture("h05")
            val l = h05.lines().toMutableList()
            val u = l.indexOfFirst { it.startsWith("  E Updated ") }
            val firstTurnStart = l.indexOfFirst { it.startsWith("  E TurnStarted") }
            moveLine(l, u, firstTurnStart + 1)
            assertRejected("G-Updated-moved-to-turn-start", "h05", l.joinToString("\n"))
        }
    }

    private fun listRow(line: String) = line.startsWith("    ") && !line.startsWith("      ")

    private fun fixture(name: String): String = File(System.getProperty("user.dir"), "../tools/fixtures/host-view-0.5/$name.txt").readText()
}
