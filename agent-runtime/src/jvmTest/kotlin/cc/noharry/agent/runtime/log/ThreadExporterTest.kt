package cc.noharry.agent.runtime.log

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.runtime.log.records.ActivatedTool
import cc.noharry.agent.runtime.log.records.FactRecord
import cc.noharry.agent.runtime.log.records.InputPart
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolsActivationRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.append
import cc.noharry.agent.runtime.log.records.create
import cc.noharry.agent.runtime.log.records.putImage
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.model.ModelImage
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end tests for [ThreadExporter]: consistent cutoff export, portable bundle verification, strict per-thread
 * `blob_refs` isolation, and tamper detection.
 */
class ThreadExporterTest {
    private val tempDirs = ArrayList<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @Test
    fun exportAndVerifyFullThreadBundleAcrossAllBlobTypes() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val log = fixture.logs.create(
                "thread-a",
                ThreadCreatedRecord("thread-a", 100L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val imageBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val loggedImage = log.putImage(ModelImage(imageBytes, "image/png", "/w/shot.png", "high"))
            val attBytes = "attachment payload".toByteArray()
            val attSha = log.putBlob(attBytes, "text/plain")
            val attRef = SessionAttachmentRef(attSha, "text/plain", attBytes.size.toLong(), "note.txt")
            val schemaBytes = """{"type":"object"}""".toByteArray()
            val schemaSha = log.putBlob(schemaBytes, "application/json")
            val factBlobBytes = "host custom blob".toByteArray()
            val factBlobSha = log.putBlob(factBlobBytes, "application/octet-stream")
            val largeOutput = "tool-output-".repeat(600) // > 4096 bytes -> folded into $blob

            log.append(UserMessageRecord("look", parts = listOf(InputPart.Image(loggedImage), InputPart.Attachment(attRef))), SpanRef("s1"))
            log.append(ToolsActivationRecord(listOf(ActivatedTool("read_file", source = "NATIVE", schema = schemaSha)), emptyList()), SpanRef("s1"))
            val toolResult = log.append(ToolResultRecord("call-1", "read_file", largeOutput, ok = true, durationMs = 4), SpanRef("s1"))
            log.append(MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Ref(toolResult.seq), toolCallId = "call-1", toolName = "read_file")), SpanRef("s1"))
            log.append(FactRecord("app", "custom", body = obj("ref" to factBlobSha)), SpanRef("s1"))
            log.flushNow()

            val bundleDir = tempDir("export-full")
            val manifest = ThreadExporter.export(fixture.logs, "thread-a", bundleDir)
            assertEquals(4, manifest.formatVersion)
            assertEquals("thread-a", manifest.threadId)
            assertEquals(5L, manifest.cutoffSeq)
            assertEquals(6L, manifest.recordCount)
            val largeSha = sha256Hex(largeOutput.toByteArray())
            val expectedShas = setOf(loggedImage.sha256, attSha, schemaSha, factBlobSha, largeSha)
            assertEquals(expectedShas, manifest.blobs.map { it.sha256 }.toSet())

            val verification = ThreadExporter.verify(bundleDir)
            assertTrue("expected valid bundle, errors=${verification.errors}", verification.ok)
            assertEquals(manifest, verification.manifest)
            assertTrue(File(bundleDir, ThreadExportCodec.MANIFEST_FILE).isFile)
            assertTrue(File(bundleDir, ThreadExportCodec.RECORDS_FILE).isFile)
            expectedShas.forEach { sha ->
                assertTrue(File(File(File(bundleDir, ThreadExportCodec.BLOBS_DIR), sha.substring(0, 2)), sha).isFile)
            }
        }
    }

    @Test
    fun exportAtExplicitCutoffExcludesLaterRecordsAndLaterBlobs() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val log = fixture.logs.create(
                "thread-cutoff",
                ThreadCreatedRecord("thread-cutoff", 10L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val earlyBody = "early-".repeat(1000)
            val lateBody = "late-".repeat(1000)
            log.append(ToolResultRecord("c1", "early", earlyBody, ok = true, durationMs = 1)) // seq 1
            log.append(ToolResultRecord("c2", "small", "tiny", ok = true, durationMs = 1)) // seq 2
            log.append(ToolResultRecord("c3", "late", lateBody, ok = true, durationMs = 1)) // seq 3
            log.flushNow()

            val bundleDir = tempDir("export-cutoff")
            val manifest = ThreadExporter.export(log, bundleDir, cutoffSeq = 2L)
            assertEquals(2L, manifest.cutoffSeq)
            assertEquals(3L, manifest.recordCount)
            val earlySha = sha256Hex(earlyBody.toByteArray())
            val lateSha = sha256Hex(lateBody.toByteArray())
            assertEquals(listOf(earlySha), manifest.blobs.map { it.sha256 })
            assertFalse(File(File(File(bundleDir, "blobs"), lateSha.substring(0, 2)), lateSha).exists())

            val verified = ThreadExporter.verify(bundleDir)
            assertTrue("cutoff bundle must verify cleanly: ${verified.errors}", verified.ok)
        }
    }

    @Test
    fun exportEnforcesStrictPerThreadIsolationAndNeverLeaksOtherThreadsBlobs() {
        LogFixture(JdbcDriver, LogFixture.QUICK).use { fixture ->
            val threadA = fixture.logs.create(
                "thread-a",
                ThreadCreatedRecord("thread-a", 10L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val threadB = fixture.logs.create(
                "thread-b",
                ThreadCreatedRecord("thread-b", 10L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val shared = "shared-content-".repeat(500)
            val onlyA = "only-a-content-".repeat(500)
            val onlyB = "only-b-secret-".repeat(500)
            val sharedSha = sha256Hex(shared.toByteArray())
            val onlyASha = sha256Hex(onlyA.toByteArray())
            val onlyBSha = sha256Hex(onlyB.toByteArray())

            threadB.append(ToolResultRecord("b1", "tool", shared, ok = true, durationMs = 1))
            threadB.append(ToolResultRecord("b2", "tool", onlyB, ok = true, durationMs = 1))
            threadA.append(ToolResultRecord("a1", "tool", shared, ok = true, durationMs = 1))
            threadA.append(ToolResultRecord("a2", "tool", onlyA, ok = true, durationMs = 1))
            // Mention thread B's blob hash inside a plain fact on thread A; thread A has no blob_refs row for it.
            threadA.append(FactRecord("app", "mention", body = obj("foreignHash" to onlyBSha)))
            threadB.flushNow()
            threadA.flushNow()

            val bundleA = tempDir("export-iso-a")
            val manifestA = ThreadExporter.export(fixture.logs, "thread-a", bundleA)
            assertEquals(setOf(sharedSha, onlyASha), manifestA.blobs.map { it.sha256 }.toSet())
            assertFalse("thread B blob must never appear in thread A export", manifestA.blobs.any { it.sha256 == onlyBSha })
            assertFalse(File(File(File(bundleA, "blobs"), onlyBSha.substring(0, 2)), onlyBSha).exists())
            assertTrue(ThreadExporter.verify(bundleA).ok)

            // If thread A holds a structured $blob pointing to thread B's CAS hash, export must refuse rather than leak.
            val forgedRef = JsonObject(mapOf(LongStrings.BLOB_KEY to JsonPrimitive(onlyBSha), LongStrings.BLOB_BYTES_KEY to JsonPrimitive(onlyB.toByteArray().size)))
            threadA.append(RecordType.TOOL_RESULT, JsonObject(mapOf("callId" to JsonPrimitive("f"), "name" to JsonPrimitive("t"), "content" to forgedRef, "ok" to JsonPrimitive(true), "durationMs" to JsonPrimitive(1))))
            threadA.flushNow()

            val forgedDir = tempDir("export-forged")
            val failure = assertThrows(LogFailedException::class.java) {
                ThreadExporter.export(fixture.logs, "thread-a", forgedDir)
            }
            assertEquals(LogErrorCodes.LOG_CORRUPT, failure.code)
            assertFalse(File(File(File(forgedDir, "blobs"), onlyBSha.substring(0, 2)), onlyBSha).exists())
        }
    }

    @Test
    fun verifyDetectsRecordsBlobsManifestAndStrayFileTampering() {
        LogFixture(MemoryDriver, LogFixture.QUICK).use { fixture ->
            val log = fixture.logs.create(
                "thread-tamper",
                ThreadCreatedRecord("thread-tamper", 10L, ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)),
            )
            val large = "integrity-check-".repeat(400)
            log.append(ToolResultRecord("c1", "check", large, ok = true, durationMs = 1))
            log.flushNow()
            val largeSha = sha256Hex(large.toByteArray())

            assertTamperFails(log, "records.jsonl sha256 mismatch") { dir ->
                val file = File(dir, ThreadExportCodec.RECORDS_FILE)
                file.writeText(file.readText().replace("check", "hack!"))
            }
            assertTamperFails(log, "sha256 mismatch") { dir ->
                val blob = File(File(File(dir, "blobs"), largeSha.substring(0, 2)), largeSha)
                val bytes = blob.readBytes()
                bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
                blob.writeBytes(bytes)
            }
            assertTamperFails(log, "is missing") { dir ->
                assertTrue(File(File(File(dir, "blobs"), largeSha.substring(0, 2)), largeSha).delete())
            }
            assertTamperFails(log, "unexpected blob file") { dir ->
                val stray = File(File(File(dir, "blobs"), "aa"), "a".repeat(64))
                stray.parentFile.mkdirs()
                stray.writeBytes("stray".toByteArray())
            }
            assertTamperFails(log, "unsupported formatVersion 3") { dir ->
                val manifestFile = File(dir, ThreadExportCodec.MANIFEST_FILE)
                manifestFile.writeText(manifestFile.readText().replace("\"formatVersion\":4", "\"formatVersion\":3"))
            }
        }
    }

    private fun assertTamperFails(log: ThreadLog, expectedError: String, tamper: (File) -> Unit) {
        val dir = tempDir("tamper")
        ThreadExporter.export(log, dir)
        tamper(dir)
        val result = ThreadExporter.verify(dir)
        assertFalse("expected verification failure for $expectedError", result.ok)
        assertTrue("expected '$expectedError' in ${result.errors}", result.errors.any { expectedError in it })
    }
}
