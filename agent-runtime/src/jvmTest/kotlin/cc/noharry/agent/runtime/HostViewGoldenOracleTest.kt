package cc.noharry.agent.runtime

import java.io.File
import java.security.MessageDigest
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

    @Test fun goldenFixturesMatchCommittedSha256Checksums() {
        val dir = File(System.getProperty("user.dir"), "../tools/fixtures/host-view-0.5")
        val actual = dir.listFiles { file -> file.isFile && file.name.startsWith("h") && file.name.endsWith(".txt") }
            .orEmpty()
            .sortedBy { it.name }
            .associate { it.name to sha256Hex(it.readBytes()) }
        assertEquals(
            "Immutable 0.5.0 golden fixtures under tools/fixtures/host-view-0.5/ must not be regenerated or altered.",
            GOLDEN_FIXTURE_SHA256,
            actual,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun listRow(line: String) = line.startsWith("    ") && !line.startsWith("      ")

    private fun fixture(name: String): String = File(System.getProperty("user.dir"), "../tools/fixtures/host-view-0.5/$name.txt").readText()

    private companion object {
        val GOLDEN_FIXTURE_SHA256 = mapOf(
            "h01.txt" to "9396240d5824b3302de2bdaf3d1b72e621588c3e7a8ccd80ab141ea2188ecf9f",
            "h02.txt" to "6ece98fd61a3bceef87f5954b45e992b26d34e324efaaffa5c9ff24c39c79e80",
            "h03.txt" to "1c55bb8a0c87300ca38a2fffded714e66af416c7aa0f30ef0838e662352ab143",
            "h04.txt" to "747708dcd6ae13a13475c877a72b080042656cb6f8af51308c678842d37ba164",
            "h05.txt" to "a45739ba9b00c1a323b328dcd5a75a8e5d009a74bd41d4b889d774a1b49a03ff",
            "h06.txt" to "3415e04c67f4b5a4ba80dcdca9408af3cd6c167cd90887a5482ed115416745a9",
            "h07.txt" to "82509503f77d6dfe33fe10bdfd6b7978182d116900467ca57ef087d70648523f",
            "h08a.txt" to "67218407639ab6da585c02157ca1954680e346756c8cf900bbc20cc800c28b74",
            "h08b.txt" to "cf8be0dfc21d2b9c3ebda3c16af91ac39d343aa457aac1ba867acfab7a9c3449",
            "h09.txt" to "e74a1281ea66e7278ff2fb2918e4d76ae7ee51d7bc60c6dcc7a86a4cc03bb77b",
            "h10.txt" to "9c3d7f8067631ee322ef604bb96a3e8e4c78d04d17afb972d39aafc8a014bf86",
            "h11.txt" to "71588f17bb2f72c38fe2c71ac9b9712791ec244832d4d194e320497452a7eb4d",
            "h12.txt" to "d750014b8bcbfce02b508a7eb5d60017d8d19f4bd84b5521eb9e0566e6ccdbb1",
            "h13.txt" to "b077c31b0d6dbf326dad3f190f7c0ca9b14e30b522baf687f3ad8225bf69ec8f",
            "h14a.txt" to "979dd12fc40a8fa781645c8d63295904c76104111938535db03994b5490c0353",
            "h14b.txt" to "71d7fd6074ae740c4e35d1b9b578d09cd5c538cd491d970d0e50acdde2df289b",
            "h14c.txt" to "6004d6881d89e799e172e210ee6cbae1543140cadc7cd13a51017b505b500061",
            "h14d.txt" to "3d6fd8398442f44da8302e787c76e7db5af1967db875773b21a8a908d3578daa",
            "h15.txt" to "d550d719778216e39d465dffe335d680c255c6db521962e837f53334527635a1",
            "h16a.txt" to "2e6227153025f2813aa1f950fb16a931871465ab51563ca3a3e5dfb751a26056",
            "h16b.txt" to "530f4f5977931dc3100be70b23f5dc8809adc14382b8d04a1991eaa220f183d0",
            "h16c.txt" to "1609fe7ac20fa1173b7629018aebbda68829431f98ab67e08e4afab4b98d5774",
            "h16d.txt" to "6ffacbcabf8f088c2ea6e72386c20563dedddeaf1bd58a39d20531a78276466f",
            "h17.txt" to "281e6544b4ff50d14e3642294812989ded8448b82b3eeb83bf5fad12ad77b452",
            "h18.txt" to "afbda593fb73d06159cb9c2179a0409c81efe87725ce808b80e623a97d96ef50",
            "h19a.txt" to "5a983b93c4f7f45985f27d887e64bed521172919c94da076e04addc8cc4ceb7d",
            "h19b.txt" to "b0a968a465474e0200a8626d14715acb996d8046b4fc7641402028ae629d0840",
            "h20.txt" to "5738c74f55931c5e2314bf9626bde37221b8446e7190207e1af1ef61af56d3b9",
            "h21.txt" to "17a95090b9daa257b3c71ffad30a8021d70759f44963a205df76bc278ef4c81e",
            "h22.txt" to "8555ef6668041d02113766f81f762173d43e94e00a9db682263d28689fff4e9f",
            "h23.txt" to "fa3a9010f5089f24c05e890a5f55b9ff403857ae38771e013f8976a07f4d8331",
            "h24.txt" to "480f4c4625760beda54f8927acbb3b2f1792ca4ac55660ca86d2a5b4a54a2be5",
            "h25.txt" to "c1db073e8d1a0b9c99226daab7290b0b895e455732419fb0f14f45eae7fffeeb",
            "h26.txt" to "1c1f66062d7ad13311937ad6aa68db74b8588e95d09e505dc5762db755b25998",
            "h27.txt" to "1a39ae2c2d9aaf08878101c7c70f6cbb709f06fb579c432bf55496449606b231",
            "h28.txt" to "d65be6e5b87a01ba1fe60213a7297abe3be500726a6302db98cd75ec6657be17",
            "h29.txt" to "bcccfd3aa4ee0192bd807846ff0381595f22be97c95373d9596cf9ff6b897fd2",
            "h30.txt" to "e03265030e2ed6fae74d39b7ffe163c848f1abba6323b2818d96734eb397fe70",
            "h31.txt" to "4275caca2fe04361ed3022af01fc03d2a717d4ea8aeb877c353e3d6a78637580",
            "h32.txt" to "434b089cc06cb00aeab8660a4a3a0ff19ecfd88020a5e72fde0f56e5fe96cb32",
            "h33.txt" to "f6148d8efd0823c102eb5d7441d29108ae0e93c1a6bbc09a8c9fe7d4f3de16bb",
        )
    }
}
