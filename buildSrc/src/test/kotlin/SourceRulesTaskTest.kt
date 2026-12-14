import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceRulesTaskTest {
    private val patterns = listOf(
        Regex(
            """^\s*(?:public|private|protected|internal|open|abstract|final|sealed|companion|expect|actual|suspend|inline|noinline|crossinline|operator|infix|tailrec|override|external|\s)*""" +
                """fun\s+(?:<[^>{]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,?.\s]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
        ),
    )

    private fun matchName(line: String): String? = patterns.firstNotNullOfOrNull { it.find(line)?.groupValues?.get(1) }

    @Test
    fun recognizesKmpExpectActualSuspendAndExtensionFunctions() {
        assertTrue(matchName("actual suspend fun openStore(path: String): Unit {") == "openStore")
        assertTrue(matchName("internal expect fun syncDirectory(path: String) {") == "syncDirectory")
        assertTrue(matchName("private inline fun <T> List<T>.foldSafe(block: (T) -> Unit) {") == "foldSafe")
        assertTrue(matchName("override suspend fun close() {") == "close")
    }

    @Test
    fun doesNotMistakeClassDeclarationForFunction() {
        assertFalse(matchName("class Example(private val id: String) {") != null)
    }
}
