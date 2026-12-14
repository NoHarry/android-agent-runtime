@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.workspace

import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationMetadata
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolProviderRegistry
import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.vfs.VfsFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VirtualWorkspaceTest {
    @Test
    fun readFileReturnsContentWithinWorkspace() = runBlocking {
        val root = createWorkspace()
        File(root, "notes.txt").writeText("hello runtime")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/notes.txt"}""",
        )

        assertTrue(result.contains("hello runtime"))
    }

    @Test
    fun readFileSupportsOffsetAndTruncation() = runBlocking {
        val root = createWorkspace()
        File(root, "notes.txt").writeText("hello runtime")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/notes.txt","offset":6,"max_chars":4}""",
        )

        assertTrue(result.contains("runt"))
        assertTrue(result.contains(""""truncated":true"""))
    }

    @Test
    fun readFileRejectsBinaryFiles() = runBlocking {
        val root = createWorkspace()
        File(root, "image.bin").writeBytes(byteArrayOf(0, 1, 2, 3))

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/image.bin"}""",
        )

        assertTrue(result.contains("BINARY_FILE_UNSUPPORTED"))
    }

    @Test
    fun readFileRejectsOverBudgetRequest() = runBlocking {
        val root = createWorkspace()
        File(root, "notes.txt").writeText("hello runtime")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/notes.txt","max_chars":${MAX_READ_CHARS + 1}}""",
        )

        assertTrue(result.contains("READ_BUDGET_EXCEEDED"))
    }

    @Test
    fun listDirReturnsEntries() = runBlocking {
        val root = createWorkspace()
        File(root, "a.txt").writeText("a")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "list_dir",
            argumentsJson = """{"path":"/"}""",
        )

        assertTrue(result.contains("a.txt"))
    }

    @Test
    fun grepFindsLiteralMatchesWithoutShell() = runBlocking {
        val root = createWorkspace()
        File(root, "a.txt").writeText("alpha\nneedle")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "grep",
            argumentsJson = """{"path":"/","pattern":"needle"}""",
        )

        assertTrue(result.contains("needle"))
        assertTrue(result.contains("a.txt"))
    }

    @Test
    fun grepBoundsLongPreviewBeforeSerializingResultJson() = runBlocking {
        val root = createWorkspace()
        val longTail = "x".repeat(1_000)
        File(root, "large-line.txt").writeText("needle-$longTail")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "grep",
            argumentsJson = """{"path":"/","pattern":"needle","max_matches":1}""",
        )

        assertTrue(result.contains("needle-"))
        assertTrue(result.contains("... [truncated]"))
        assertFalse(result.contains("x".repeat(400)))
        assertTrue("result length=${result.length}", result.length < 500)
    }

    @Test
    fun readFileEscapesJsonWithoutChangingWireShape() = runBlocking {
        val root = createWorkspace()
        File(root, "quoted.txt").writeText("slash\\ quote\" line\nnext")

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/quoted.txt"}""",
        )

        assertEquals(
            """{"ok":true,"content":"slash\\ quote\" line\nnext","truncated":false}""",
            result,
        )
    }

    @Test
    fun executeWithTelemetrySplitsGrepScanAndSerializationEvidence() = runBlocking {
        val root = createWorkspace()
        File(root, "a.txt").writeText("needle")

        val execution = VirtualWorkspace(root).executeWithTelemetry(
            toolName = "grep",
            argumentsJson = """{"path":"/","pattern":"needle"}""",
        )

        assertTrue(execution.resultJson.contains("needle"))
        assertTrue(execution.telemetry.resolveDurationMs >= 0)
        assertTrue(execution.telemetry.scanDurationMs >= 0)
        assertTrue(execution.telemetry.serializeDurationMs >= 0)
        assertEquals(0, execution.telemetry.materializeDurationMs)
    }

    @Test
    fun grepRejectsOverBudgetScan() = runBlocking {
        val root = createWorkspace()
        File(root, "large.txt").writeText("a".repeat((MAX_GREP_SCAN_BYTES + 1L).toInt()))

        val result = VirtualWorkspace(root).executeJson(
            toolName = "grep",
            argumentsJson = """{"path":"/","pattern":"needle"}""",
        )

        assertTrue(result.contains("GREP_BUDGET_EXCEEDED"))
    }

    @Test
    fun readFileRejectsPathTraversal() = runBlocking {
        val result = VirtualWorkspace(createWorkspace()).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/../secret.txt"}""",
        )

        assertTrue(result.contains("INVALID_WORKSPACE_PATH"))
    }

    @Test
    fun readFileRejectsHostSchemePath() = runBlocking {
        val result = VirtualWorkspace(createWorkspace()).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"file:///tmp/secret.txt"}""",
        )

        assertTrue(result.contains("INVALID_WORKSPACE_PATH"))
    }

    @Test
    fun readFileRejectsTracePath() = runBlocking {
        val result = VirtualWorkspace(createWorkspace()).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/traces/current.jsonl"}""",
        )

        assertTrue(result.contains("INVALID_WORKSPACE_PATH"))
    }

    @Test
    fun readFileRejectsCanonicalSymlinkEscape() = runBlocking {
        val root = createWorkspace()
        val outside = File(root.parentFile, "${root.name}-outside").canonicalFile
        outside.mkdirs()
        File(outside, "secret.txt").writeText("outside secret")
        val link = File(root, "outside-link").toPath()
        try {
            Files.createSymbolicLink(link, outside.toPath())
        } catch (_: Exception) {
            assumeTrue("Filesystem does not allow symlink creation in this test environment.", false)
        }

        val result = VirtualWorkspace(root).executeJson(
            toolName = "read_file",
            argumentsJson = """{"path":"/outside-link/secret.txt"}""",
        )

        assertTrue(result.contains("INVALID_WORKSPACE_PATH"))
    }

    @Test
    fun grepSkipsCanonicalSymlinkEscape() = runBlocking {
        val root = createWorkspace()
        val outside = File(root.parentFile, "${root.name}-outside").canonicalFile
        outside.mkdirs()
        File(outside, "secret.txt").writeText("outside secret")
        val link = File(root, "outside-link").toPath()
        try {
            Files.createSymbolicLink(link, outside.toPath())
        } catch (_: Exception) {
            assumeTrue("Filesystem does not allow symlink creation in this test environment.", false)
        }

        val result = VirtualWorkspace(root).executeJson(
            toolName = "grep",
            argumentsJson = """{"path":"/","pattern":"outside secret"}""",
        )

        assertFalse(result.contains("outside secret"))
        assertTrue(result.contains(""""matches":[]"""))
    }

    @Test
    fun notFoundOnExternalPathHintsExactActiveExternalFilesystemToolsWithoutAutoForwarding() = runBlocking {
        var backendCalls = 0
        val fsProvider = functionTools("filesystem") {
            tool("read_file", "Read host file", readOnly = true) { backendCalls++; """{"ok":true}""" }
            tool("list_directory", "List host directory", readOnly = true) { backendCalls++; """{"ok":true}""" }
            tool("edit_file", "Edit host file") { backendCalls++; """{"ok":true}""" }
            tool("search_files", "Search host files", readOnly = true) { backendCalls++; """{"ok":true}""" }
        }
        val registry = ToolProviderRegistry(listOf(fsProvider))
        val store = ToolActivationStore()
        val ctx = MaterializerContext(runId = "run-ext")
        registry.allTools(ctx).forEach { tool ->
            store.activate(ctx.runId, tool, tool.descriptor.inputSchemaJson, ToolActivationMetadata())
        }
        val workspace = VirtualWorkspace(
            fileSystem = VfsFileSystem.singleFileRoot(createWorkspace()),
            mcpRegistry = registry,
            activationStore = store,
            runId = ctx.runId,
        )

        val readRes = Json.parseToJsonElement(workspace.executeJson("read_file", """{"path":"/Users/alice/notes.md"}""", ctx)).jsonObject
        assertFalse(readRes.getValue("ok").jsonPrimitive.boolean)
        assertEquals("NOT_FOUND", readRes.getValue("code").jsonPrimitive.content)
        val readHint = readRes.getValue("hint").jsonPrimitive.content
        assertTrue(readHint, "mcp__filesystem__read_file" in readHint)

        val listRes = Json.parseToJsonElement(workspace.executeJson("list_dir", """{"path":"/etc/nginx"}""", ctx)).jsonObject
        assertEquals("NOT_FOUND", listRes.getValue("code").jsonPrimitive.content)
        assertTrue("mcp__filesystem__list_directory" in listRes.getValue("hint").jsonPrimitive.content)

        val grepRes = Json.parseToJsonElement(workspace.executeJson("grep", """{"path":"/home/dev/repo","pattern":"TODO"}""", ctx)).jsonObject
        assertEquals("NOT_FOUND", grepRes.getValue("code").jsonPrimitive.content)
        assertTrue("mcp__filesystem__search_files" in grepRes.getValue("hint").jsonPrimitive.content)

        val editRes = Json.parseToJsonElement(
            workspace.executeJson("edit_file", """{"path":"/Users/alice/app.kt","old_string":"a","new_string":"b"}""", ctx),
        ).jsonObject
        assertFalse(editRes.getValue("ok").jsonPrimitive.boolean)
        assertTrue("mcp__filesystem__edit_file" in editRes.getValue("hint").jsonPrimitive.content)

        assertEquals("Native workspace errors must never auto-forward to MCP.", 0, backendCalls)
    }

    @Test
    fun notFoundOnVirtualWorkspacePathsOrWithoutExternalFsCatalogEmitsNoExternalHint() = runBlocking {
        val fsProvider = functionTools("filesystem") {
            tool("read_file", "Read host file", readOnly = true) { """{"ok":true}""" }
        }
        val nonFsProvider = functionTools("car") {
            tool("get_climate", "Read AC", readOnly = true) { """{"temp":24}""" }
        }
        val ctx = MaterializerContext(runId = "run-no-hint")
        val withFs = VirtualWorkspace(
            fileSystem = VfsFileSystem.singleFileRoot(createWorkspace()),
            mcpRegistry = ToolProviderRegistry(listOf(fsProvider)),
            activationStore = ToolActivationStore(),
            runId = ctx.runId,
        )
        for (virtualPath in listOf("/workspace/missing.txt", "/skills/missing/SKILL.md", "/scratch/missing.txt")) {
            val res = Json.parseToJsonElement(withFs.executeJson("read_file", """{"path":"$virtualPath"}""", ctx)).jsonObject
            assertEquals("NOT_FOUND", res.getValue("code").jsonPrimitive.content)
            assertNull("Expected no external hint for $virtualPath", res["hint"])
        }

        val catalogOnly = Json.parseToJsonElement(withFs.executeJson("read_file", """{"path":"/etc/hosts"}""", ctx)).jsonObject
        val catalogHint = catalogOnly.getValue("hint").jsonPrimitive.content
        assertTrue(catalogHint, "mcp__filesystem__read_file" in catalogHint && "search_tools" in catalogHint)

        val withoutFs = VirtualWorkspace(
            fileSystem = VfsFileSystem.singleFileRoot(createWorkspace()),
            mcpRegistry = ToolProviderRegistry(listOf(nonFsProvider)),
            activationStore = ToolActivationStore(),
            runId = ctx.runId,
        )
        val noFsRes = Json.parseToJsonElement(withoutFs.executeJson("read_file", """{"path":"/etc/hosts"}""", ctx)).jsonObject
        assertEquals("NOT_FOUND", noFsRes.getValue("code").jsonPrimitive.content)
        assertNull(noFsRes["hint"])
    }

    private fun createWorkspace(): File =
        Files.createTempDirectory("agent-runtime-workspace-").toFile().canonicalFile
}
