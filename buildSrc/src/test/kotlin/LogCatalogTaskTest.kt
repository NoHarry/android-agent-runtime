import java.io.File
import java.util.concurrent.Callable
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The catalogue the test sets, loaded by the task from its classpath as it loads the runtime's. */
class FakeLogCatalog : Callable<String> {
    override fun call(): String = System.getProperty(PROPERTY) ?: error("No catalogue set.")

    companion object {
        const val PROPERTY = "logCatalogTaskTest.catalogue"
    }
}

/** `logCatalogCheck` and `logCatalogDump` (`docs/design/log-as-source-detail.md` 10.2). */
class LogCatalogTaskTest {
    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun clear() {
        System.clearProperty(FakeLogCatalog.PROPERTY)
    }

    @Test
    fun theCheckPassesWhenTheCodecsMatchTheCommittedFile() {
        val check = task(dump = false)
        commit(check, CATALOGUE)
        codecs(CATALOGUE)

        check.run()
    }

    @Test
    fun theCheckFailsOnAnUnrecordedChangeThatOnlyAdds() {
        val check = task(dump = false)
        commit(check, CATALOGUE)
        codecs(CATALOGUE.replace("  arguments string\n", "  arguments string\n  retries int?\n") + "\nnew.type\n  a string\n")

        val message = assertThrows(GradleException::class.java) { check.run() }.message!!

        assertTrue(message, "+ tool.call: retries int?" in message)
        assertTrue(message, "+ new.type (new)" in message)
        assertTrue(message, "only adds" in message)
        assertTrue(message, "./gradlew logCatalogDump" in message)
    }

    @Test
    fun theCheckFailsOnAChangeThatDoesNotOnlyAdd() {
        val changes = listOf(
            "  index int\n" to "  index long\n",
            "  writtenId string?\n" to "  writtenId string\n",
            "  kind enum(A|B)\n" to "  kind enum(A|B|C)\n",
            "  arguments string\n" to "",
            "  arguments string\n" to "  arguments string\n  required string\n",
            "fact ign\n" to "fact\n",
        )
        changes.forEach { (before, after) ->
            val check = task(dump = false)
            commit(check, CATALOGUE)
            codecs(CATALOGUE.replace(before, after))

            val message = assertThrows(GradleException::class.java) { check.run() }.message!!

            assertTrue(message, "does not only add" in message)
        }
    }

    @Test
    fun aRemovedTypeOrAReorderedFieldDoesNotOnlyAdd() {
        val reordered = CATALOGUE.replace("  callId string\n  writtenId string?\n", "  writtenId string?\n  callId string\n")
        val removed = CATALOGUE.substringBefore("\nfact ign")
        listOf(reordered to "fields reordered", removed to "- fact (removed)").forEach { (rendered, shown) ->
            val check = task(dump = false)
            commit(check, CATALOGUE)
            codecs(rendered)

            val message = assertThrows(GradleException::class.java) { check.run() }.message!!

            assertTrue(message, shown in message)
            assertTrue(message, "does not only add" in message)
        }
    }

    @Test
    fun fieldsOfANewOptionalObjectOnlyAdd() {
        val check = task(dump = false)
        commit(check, CATALOGUE)
        codecs(CATALOGUE.replace("  arguments string\n", "  arguments string\n  origin object?\n  origin.name string\n"))

        val message = assertThrows(GradleException::class.java) { check.run() }.message!!

        assertTrue(message, "+ tool.call: origin.name string" in message)
        assertTrue(message, "only adds" in message)
        assertFalse(message, "(required)" in message)
    }

    @Test
    fun aSchemaChangeAsksForAUserVersionStep() {
        val withSchema = CATALOGUE + "\nschema\n  user_version 1\n  meta CREATE TABLE meta (key TEXT PRIMARY KEY)\n"
        val changes = listOf(
            withSchema.replace("(key TEXT PRIMARY KEY)", "(key TEXT PRIMARY KEY, at INTEGER)") to "without a user_version step",
            withSchema.replace("user_version 1", "user_version 2") + "  extra CREATE TABLE extra (x)\n" to "schema changed:",
        )
        changes.forEach { (rendered, shown) ->
            val check = task(dump = false)
            commit(check, withSchema)
            codecs(rendered)

            val message = assertThrows(GradleException::class.java) { check.run() }.message!!

            assertTrue(message, shown in message)
            assertTrue(message, "~ schema:" in message || "+ schema:" in message)
            assertFalse(message, "does not only add" in message)
        }
    }

    @Test
    fun aMissingFileFailsTheCheck() {
        val check = task(dump = false)
        codecs(CATALOGUE)

        val message = assertThrows(GradleException::class.java) { check.run() }.message!!

        assertTrue(message, "log-catalog.txt is missing" in message)
    }

    @Test
    fun theDumpWritesWhatTheCheckThenAccepts() {
        val dump = task(dump = true)
        codecs(CATALOGUE)

        dump.run()

        assertEquals(CATALOGUE, dump.catalogFile.get().asFile.readText())
        task(dump = false).run()
    }

    private fun task(dump: Boolean): LogCatalogTask {
        val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
        val name = if (dump) "logCatalogDump" else "logCatalogCheck"
        return project.tasks.register(name, LogCatalogTask::class.java) {
            classpath.from(locationOf(FakeLogCatalog::class.java), locationOf(Unit::class.java))
            catalogClass.set(FakeLogCatalog::class.java.name)
            catalogFile.set(File(projectDir, "log/log-catalog.txt"))
            this.dump.set(dump)
        }.get()
    }

    private val projectDir: File by lazy { folder.newFolder("project") }

    private fun commit(task: LogCatalogTask, text: String) {
        task.catalogFile.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
    }

    private fun codecs(text: String) {
        System.setProperty(FakeLogCatalog.PROPERTY, text)
    }

    private fun locationOf(type: Class<*>): File = File(type.protectionDomain.codeSource.location.toURI())

    private companion object {
        val CATALOGUE = """
            |# A catalogue.
            |format 3
            |
            |tool.call
            |  request long
            |  index int
            |  callId string
            |  writtenId string?
            |  kind enum(A|B)
            |  arguments string
            |
            |fact ign
            |  ns string
            |  body json-object
            |
        """.trimMargin()
    }
}
