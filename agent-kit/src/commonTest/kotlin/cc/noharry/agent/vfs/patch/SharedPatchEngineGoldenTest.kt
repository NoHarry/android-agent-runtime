@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.vfs.patch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SharedPatchEngineGoldenTest {
    @Test
    fun parsesAndAppliesAddUpdateMoveDeleteAndUnifiedHunksWithCrlfPreserved() {
        val patch = """
            *** Begin Patch
            *** Add File: new.txt
            +alpha
            +beta
            *** Update File: main.kt
            @@ -1,3 +1,3 @@
             fun greet() {
            -    println("old")
            +    println("new")
             }
            *** Update File: old.txt
            *** Move to: moved.txt
            *** Delete File: obsolete.txt
            *** End Patch
        """.trimIndent()

        val parsed = ApplyPatchParser.parse(patch)
        assertEquals(4, parsed.operations.size)
        val updateOp = parsed.operations[1] as PatchOperation.UpdateFile
        val crlfOriginal = "fun greet() {\r\n    println(\"old\")\r\n}\r\n"
        val applied = HunkApplier.applyHunks(crlfOriginal, updateOp.hunks, "main.kt")
        assertEquals("fun greet() {\r\n    println(\"new\")\r\n}\r\n", applied.bytes.decodeToString())
        assertEquals(1, applied.addedLines)
        assertEquals(1, applied.removedLines)
    }

    @Test
    fun enforcesStrictUtf8AmbiguityDiagnosticsAndBoundedReplaceAll() {
        val badUtf8 = byteArrayOf(0x68, 0x69, 0xFF.toByte(), 0xFE.toByte(), 0x0A)
        val utf8Err = assertFailsWith<PatchException> { HunkApplier.decodeUtf8Strict(badUtf8, "bad.txt") }
        assertEquals(PatchErrorCodes.PATCH_INVALID_UTF8, utf8Err.code)

        val ambig = assertFailsWith<PatchException> {
            TextEditPlanner.planEdit("foo\nbar\nfoo\n", "foo", "baz", "dup.txt", replaceAll = false)
        }
        assertEquals(PatchErrorCodes.EDIT_AMBIGUOUS_MATCH, ambig.code)
        assertTrue(ambig.message.contains("lines 1, 3"))

        val crlfEdit = TextEditPlanner.planEdit("a\r\nb\r\nc\r\n", "b\nc", "B\nC", "win.txt")
        assertEquals("a\r\nB\r\nC\r\n", crlfEdit.updatedText)

        val hugeErr = assertFailsWith<PatchException> {
            TextEditPlanner.planEdit("a".repeat(20_000), "a", "x".repeat(100), "expand.txt", replaceAll = true, maxFileBytes = 64_000L)
        }
        assertEquals(PatchErrorCodes.PATCH_TOO_LARGE, hugeErr.code)
    }

    @Test
    fun boundedDiffBuilderTruncatesCleanlyAtLimit() {
        val diff = BoundedDiffBuilder(maxChars = 64)
        diff.appendAddDiff("huge.txt", List(50) { "line-$it-0123456789" })
        val rendered = diff.build()
        assertTrue(diff.truncated)
        assertTrue(rendered.endsWith("... [diff truncated]"))
        assertTrue(rendered.length <= 100)
    }
}
