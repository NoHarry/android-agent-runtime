package cc.noharry.agent.migrator

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.BLOB_STRING_BYTES
import cc.noharry.agent.runtime.log.LogFixture
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.RequestHeader
import cc.noharry.agent.runtime.log.RequestRebuild
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.runtime.log.projections.HistoryProjection
import cc.noharry.agent.runtime.log.projections.ProjectedText
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.InputPart
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunKind
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.SystemPart
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.blobSource
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.runtime.log.store.StorageMode
import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.model.ModelImage
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelTool
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end tests for [Format4Migrator]: read-only v1 ingestion, 4 KiB string re-folding, multi-part blob CAS
 * migration, strict per-thread `blob_refs` isolation, `HistoryProjection` + `RequestRebuild` parity, stale snapshot
 * omission, crash/rollback safety, idempotency on Format 4 stores, and live Format 4 runtime reopen + append.
 */
class Format4MigratorTest {
    private val tempDirs = ArrayList<File>()

    @After
    fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @Test
    fun outOfPlaceMigrationPreservesV1UntouchedRefolds4kAndVerifiesHistoryAndRequestParity() {
        val base = tempDir("f4-migrate-oop-")
        val src = File(base, "v1-root")
        val dst = File(base, "v4-root")
        val fixture = createRichV1Store(src)
        val v1BeforeSha = LogSchema.sha256Hex(File(src, LogSchema.DATABASE).readBytes())

        val result = Format4Migrator.migrate(src, dst)
        assertEquals(Format4MigrationStatus.MIGRATED, result.status)
        assertNull(result.backupRoot)
        val report = requireNotNull(result.report)
        assertEquals(3, report.logCount)
        assertEquals(2, report.threadCount)
        assertEquals(1, report.verifiedModelRequests)
        assertEquals(2, report.verifiedThreads)
        assertTrue("expected 4 KiB+ strings re-folded: ${report.foldedStringCount}", report.foldedStringCount >= 4)

        assertEquals(v1BeforeSha, LogSchema.sha256Hex(File(src, LogSchema.DATABASE).readBytes()))
        assertFalse(File(src, "${LogSchema.DATABASE}-wal").exists())
        assertMigratedDbInternals(dst, fixture)
        assertLiveFormat4ThreadLogsAndAppend(dst, fixture)
    }

    private fun assertMigratedDbInternals(dst: File, fixture: RichV1Fixture) {
        DriverManager.getConnection("jdbc:sqlite:${File(dst, LogSchema.DATABASE).absolutePath}").use { c ->
            assertEquals(2L, queryLong(c, "PRAGMA user_version"))
            assertEquals(0L, queryLong(c, "SELECT count(*) FROM snapshots"))
            assertEquals(0L, queryLong(c, "SELECT count(*) FROM indexes"))
            assertTrue(queryString(c, "SELECT value FROM meta WHERE key='log-id-floor'")!!.toLong() >= 3L)
            assertEquals("4", queryString(c, "SELECT value FROM meta WHERE key='format_version'"))
            val rawUser = Json.parseToJsonElement(
                queryString(c, "SELECT data FROM records WHERE id = ${LogSchema.recordId(1L, 3L)}")!!,
            ) as JsonObject
            assertTrue("inline 6 KiB prompt folded into \$blob", rawUser["text"] is JsonObject)
        }
        assertFalse(
            "orphan blob must not be migrated",
            File(File(File(dst, LogSchema.BLOBS_DIR), fixture.orphanSha.substring(0, 2)), fixture.orphanSha).exists(),
        )
    }

    private fun assertLiveFormat4ThreadLogsAndAppend(dst: File, fixture: RichV1Fixture) {
        ThreadLogs(dst, JdbcLogStorage.Factory(), settings = LogFixture.QUICK).use { logs ->
            assertEquals(StorageMode.WRITER, logs.mode)
            logs.register(HistoryProjection, threads = true, hostStream = false)
            assertEquals(0L, logs.host().logId)
            assertEquals(LogState.Open, logs.host().state)

            val alpha = requireNotNull(logs.open("thread-alpha"))
            assertEquals(LogState.Open, alpha.state)
            val rebuiltMessages: List<ModelMessage> = alpha.read(HistoryProjection) { state -> state.messages(alpha.blobSource) }
            assertEquals(fixture.expectedAlphaMessages, rebuiltMessages)
            assertEquals(emptyList<Long>(), RequestRebuild.mismatches(alpha.records(0L, alpha.lastSeq).toList(), alpha.blobSource))
            val hasBlobRef = alpha.read(HistoryProjection) { state ->
                state.nodes.any { it.projected.content is ProjectedText.BlobRef }
            }
            assertTrue("migrated large text should project as ProjectedText.BlobRef", hasBlobRef)

            val beta = requireNotNull(logs.open("thread-beta"))
            assertArrayEquals(fixture.imgBytes, alpha.readBlob(fixture.imgSha))
            assertNull("beta must not read alpha's image blob", beta.readBlob(fixture.imgSha))
            assertNull("alpha must not read beta's private blob", alpha.readBlob(fixture.betaPrivateSha))
            assertArrayEquals(fixture.betaPrivateBytes, beta.readBlob(fixture.betaPrivateSha))

            val created = obj("id" to "thread-gamma", "createdAt" to 9000L, "origin" to "USER", "options" to obj("approvalPolicy" to "ASK"))
            val newThread = logs.create("thread-gamma", created)
            assertTrue("new log id must stay above deleted log 3", newThread.logId > 3L)
            newThread.flushBlocking()
        }
    }

    @Test
    fun inPlaceMigrationSwapsAtomicallyCreatesBackupAndIsIdempotentOnFormat4() {
        val base = tempDir("f4-migrate-inplace-")
        val root = File(base, "store")
        createRichV1Store(root)
        val originalV1Bytes = File(root, LogSchema.DATABASE).readBytes()

        val first = Format4Migrator.migrateInPlace(root)
        assertEquals(Format4MigrationStatus.MIGRATED, first.status)
        val backup = requireNotNull(first.backupRoot)
        assertTrue(backup.isDirectory)
        assertTrue(backup.name.startsWith("store.v1-backup-"))
        assertArrayEquals(originalV1Bytes, File(backup, LogSchema.DATABASE).readBytes())

        // Re-running on already-Format-4 root cleanly returns ALREADY_MIGRATED without touching files or adding backups.
        val entriesBefore = base.list().orEmpty().sorted()
        val second = Format4Migrator.migrateInPlace(root)
        assertEquals(Format4MigrationStatus.ALREADY_MIGRATED, second.status)
        assertNull(second.backupRoot)
        assertEquals(entriesBefore, base.list().orEmpty().sorted())

        // Out-of-place migrate on Format 4 root also returns ALREADY_MIGRATED cleanly.
        val third = Format4Migrator.migrate(root, File(base, "should-not-create"))
        assertEquals(Format4MigrationStatus.ALREADY_MIGRATED, third.status)
        assertFalse(File(base, "should-not-create").exists())
    }

    @Test
    fun verificationGateRejectsTamperedCasFileAndCleansUpStagingLeavingV1Untouched() {
        val base = tempDir("f4-migrate-tamper-")
        val root = File(base, "store")
        val fixture = createRichV1Store(root)
        val beforeBytes = File(root, LogSchema.DATABASE).readBytes()

        val err = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrateInPlaceInternal(root) { point, staging ->
                if (point == MigrationFaultPoint.AFTER_BUILD_BEFORE_VERIFY) {
                    val casFile = File(File(File(staging, LogSchema.BLOBS_DIR), fixture.imgSha.substring(0, 2)), fixture.imgSha)
                    casFile.writeBytes(ByteArray(fixture.imgBytes.size) { 0x5A })
                }
            }
        }
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("Corrupt CAS blob"))
        assertArrayEquals(beforeBytes, File(root, LogSchema.DATABASE).readBytes())
        assertEquals(listOf("store"), base.list().orEmpty().sorted())
    }

    @Test
    fun crashAfterBackupMoveRollsBackAndRestoresExactV1Store() {
        val base = tempDir("f4-migrate-rollback-")
        val root = File(base, "store")
        createRichV1Store(root)
        val beforeBytes = File(root, LogSchema.DATABASE).readBytes()

        assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrateInPlaceInternal(root) { point, _ ->
                if (point == MigrationFaultPoint.AFTER_BACKUP_MOVE_BEFORE_PROMOTE) {
                    throw IOException("simulated crash mid-swap")
                }
            }
        }
        assertTrue(root.isDirectory)
        assertArrayEquals(beforeBytes, File(root, LogSchema.DATABASE).readBytes())
        assertEquals(listOf("store"), base.list().orEmpty().sorted())
    }

    @Test
    fun keepStagingOnFailurePreservesIdentifiableStagingDirAndLeavesV1Untouched() {
        val base = tempDir("f4-migrate-keep-staging-")
        val root = File(base, "store")
        createRichV1Store(root)
        val beforeBytes = File(root, LogSchema.DATABASE).readBytes()

        assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrateInPlaceInternal(
                root,
                options = Format4MigrationOptions(keepStagingOnFailure = true),
            ) { point, _ ->
                if (point == MigrationFaultPoint.BEFORE_SWAP) throw IOException("simulated halt")
            }
        }
        assertArrayEquals(beforeBytes, File(root, LogSchema.DATABASE).readBytes())
        val stagingDirs = base.listFiles().orEmpty().filter { it.name.startsWith("store.migrating-") }
        assertEquals(1, stagingDirs.size)
    }

    @Test
    fun rejectsCrossThreadBlobLeakAndMissingV1BlobParts() {
        val base = tempDir("f4-migrate-leak-")
        val root = File(base, "store")
        val fixture = createRichV1Store(root)
        DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).absolutePath}").use { c ->
            // Inject a record on thread-beta (log 2) referencing thread-alpha's hugeSha without owning a blob_ref!
            c.prepareStatement(
                "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, 3100, 'user.message', 's2', 's2', NULL, 0, ?)",
            ).use { ps ->
                ps.setLong(1, LogSchema.recordId(2L, 2L))
                ps.setString(2, """{"text":{"${'$'}blob":"${fixture.hugeSha}","n":${fixture.hugeBytes.size}},"parts":[],"origin":"TURN"}""")
                ps.executeUpdate()
            }
        }

        val err = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrate(root, File(base, "out"))
        }
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("not owned by its blob_refs"))
        assertFalse(File(base, "out").exists())
    }

    @Test
    fun migratesWalModeV1DatabaseWithUncheckpointedWalRows() {
        val base = tempDir("f4-migrate-wal-")
        val src = File(base, "wal-v1")
        val dst = File(base, "wal-v4")
        createRichV1Store(src, walMode = true)
        DriverManager.getConnection("jdbc:sqlite:${File(src, LogSchema.DATABASE).absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA wal_autocheckpoint = 0")
                st.execute(
                    "INSERT INTO records(id, t, type, span, turn, cause, ign, data) " +
                        "VALUES(${LogSchema.recordId(2L, 2L)}, 3150, 'fact', NULL, NULL, NULL, 1, '{\"ns\":\"t\",\"kind\":\"wal_row\",\"body\":{}}')",
                )
            }
            assertTrue("expected non-empty WAL", File(src, "${LogSchema.DATABASE}-wal").length() > 0L)
            val result = Format4Migrator.migrate(src, dst)
            assertEquals(Format4MigrationStatus.MIGRATED, result.status)
        }
        ThreadLogs(dst, JdbcLogStorage.Factory(), settings = LogFixture.QUICK).use { logs ->
            val beta = requireNotNull(logs.open("thread-beta"))
            assertEquals(2L, beta.lastSeq)
            assertEquals("fact", beta.records(0L, beta.lastSeq).toList().last().type)
        }
    }

    private class RichV1Fixture(
        val hugeSha: String,
        val hugeBytes: ByteArray,
        val imgSha: String,
        val imgBytes: ByteArray,
        val betaPrivateSha: String,
        val betaPrivateBytes: ByteArray,
        val orphanSha: String,
        val expectedAlphaMessages: List<ModelMessage>,
    )

    @Test
    fun migratedStoreOpensInAgentRuntimeBuilderAndAcceptsNewThreads() {
        val base = tempDir("f4-migrate-runtime-")
        val src = File(base, "v1")
        val dst = File(base, "v4")
        createRichV1Store(src)
        assertEquals(Format4MigrationStatus.MIGRATED, Format4Migrator.migrate(src, dst).status)

        AgentRuntimeBuilder.create().storage(dst).buildStore().use { runtime ->
            runBlocking {
                val ids = runtime.listThreads().map { it.id }.toSet()
                assertTrue("expected migrated threads: $ids", ids.containsAll(setOf("thread-alpha", "thread-beta")))
            }
            val created = runtime.startThread()
            assertNotNull(created.id)
        }
        val report = Format4Migrator.verifyFormat4(dst)
        assertEquals(3, report.threadCount)
        assertEquals(3, report.verifiedThreads)
    }

    @Test
    fun standaloneVerifyAndUnsupportedSchemaRejectionWorkCleanly() {
        val base = tempDir("f4-migrate-verify-")
        val src = File(base, "v1")
        val dst = File(base, "v4")
        val fixture = createRichV1Store(src)
        Format4Migrator.migrate(src, dst)

        val pairReport = Format4Migrator.verifyMigrated(src, dst)
        assertEquals(2, pairReport.verifiedThreads)
        assertEquals(1, pairReport.verifiedModelRequests)

        val standalone = Format4Migrator.verifyFormat4(dst)
        assertEquals(2, standalone.verifiedThreads)

        // Tamper CAS file -> verifyFormat4 must reject it.
        val casFile = File(File(File(dst, LogSchema.BLOBS_DIR), fixture.imgSha.substring(0, 2)), fixture.imgSha)
        casFile.writeBytes(ByteArray(fixture.imgBytes.size) { 0x11 })
        assertThrows(Format4MigrationException::class.java) { Format4Migrator.verifyFormat4(dst) }

        // Wrong application_id & unsupported user_version rejected.
        val foreign = File(base, "foreign").apply { mkdirs() }
        DriverManager.getConnection("jdbc:sqlite:${File(foreign, LogSchema.DATABASE).absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA application_id = 12345")
                st.execute("PRAGMA user_version = 1")
                st.execute("CREATE TABLE t (x INTEGER)")
            }
        }
        assertThrows(Format4MigrationException::class.java) { Format4Migrator.migrate(foreign, File(base, "foreign-out")) }

        val newer = File(base, "newer").apply { mkdirs() }
        DriverManager.getConnection("jdbc:sqlite:${File(newer, LogSchema.DATABASE).absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
                st.execute("PRAGMA user_version = 3")
                st.execute("CREATE TABLE t (x INTEGER)")
            }
        }
        assertThrows(Format4MigrationException::class.java) { Format4Migrator.migrate(newer, File(base, "newer-out")) }
    }

    @Test
    fun subprocessKillMidSwapRecoveredAutomaticallyByStoreOpening() {
        val base = tempDir("f4-sigkill-open-")
        val root = File(base, "store")
        val fixture = createRichV1Store(root)
        killChildMidSwap(root, File(base, "ready.signal"))

        assertFalse("root must be absent right after SIGKILL mid-swap", root.exists())
        val marker = Format4SwapMarker.markerFile(root)
        assertTrue("durable swap marker must exist after SIGKILL", marker.isFile)

        // Opening via ThreadLogs/StoreOpening must recover staging -> root instead of creating an empty DB.
        assertLiveFormat4ThreadLogsAndAppend(root, fixture)
        assertFalse("swap marker must be deleted after recovery", marker.exists())
        assertEquals(3, Format4Migrator.verifyFormat4(root).threadCount)
    }

    @Test
    fun subprocessKillMidSwapRecoveredByRetryingFormat4Migrator() {
        val base = tempDir("f4-sigkill-retry-")
        val root = File(base, "store")
        val fixture = createRichV1Store(root)
        killChildMidSwap(root, File(base, "ready.signal"))

        assertFalse(root.exists())
        assertTrue(Format4SwapMarker.markerFile(root).isFile)

        val retried = Format4Migrator.migrateInPlace(root)
        assertEquals(Format4MigrationStatus.ALREADY_MIGRATED, retried.status)
        assertFalse(Format4SwapMarker.markerFile(root).exists())
        assertLiveFormat4ThreadLogsAndAppend(root, fixture)
    }

    @Test
    fun interruptedSwapMarkerHandlesBackupRestoreAndExistingRootCleanup() {
        // Case B: root and staging absent, backup present -> restores backup -> root.
        val baseB = tempDir("f4-marker-caseb-")
        val rootB = File(baseB, "store")
        createRichV1Store(rootB)
        val v1Bytes = File(rootB, LogSchema.DATABASE).readBytes()
        val backupB = File(baseB, "store.v1-backup-20261214T000000Z")
        val missingStagingB = File(baseB, "store.migrating-deadbeef0000")
        val markerB = Format4SwapMarker.write(rootB, missingStagingB, backupB, Format4Migrator::defaultSyncDirectory)
        assertTrue(rootB.renameTo(backupB))

        assertTrue(Format4Migrator.recoverInterruptedSwap(rootB))
        assertTrue(rootB.isDirectory)
        assertFalse(markerB.exists())
        assertArrayEquals(v1Bytes, File(rootB, LogSchema.DATABASE).readBytes())

        // Case C: root exists + stale staging + marker -> cleans stale staging and deletes marker.
        val baseC = tempDir("f4-marker-casec-")
        val rootC = File(baseC, "store")
        createRichV1Store(rootC)
        val staleStagingC = File(baseC, "store.migrating-stale1234567").apply { mkdirs(); File(this, "tmp").writeText("x") }
        val backupC = File(baseC, "store.v1-backup-20261214T000001Z")
        val markerC = Format4SwapMarker.write(rootC, staleStagingC, backupC, Format4Migrator::defaultSyncDirectory)

        assertTrue(Format4Migrator.recoverInterruptedSwap(rootC))
        assertTrue(rootC.isDirectory)
        assertFalse(staleStagingC.exists())
        assertFalse(markerC.exists())
    }

    @Test
    fun recreatedEmptyRootWithActiveMarkerPromotesValidStagingAndPreservesAlreadyPromotedFormat4() {
        // Case 1: kill between root->backup and staging->root, host recreates empty root dir -> promotes staging.
        val base = tempDir("f4-marker-empty-root-")
        val root = File(base, "store")
        val fixture = createRichV1Store(root)
        val staging = File(base, "store.migrating-abcdef123456")
        assertEquals(Format4MigrationStatus.MIGRATED, Format4Migrator.migrate(root, staging).status)
        val backup = File(base, "store.v1-backup-20261214T000010Z")
        val marker = Format4SwapMarker.write(root, staging, backup, Format4Migrator::defaultSyncDirectory)
        assertTrue(root.renameTo(backup))
        assertTrue(root.mkdir())
        assertEquals(emptyList<String>(), root.list().orEmpty().toList())

        assertLiveFormat4ThreadLogsAndAppend(root, fixture)
        assertFalse("marker must be removed after promoting staging", marker.exists())
        assertFalse("staging must be moved into root", staging.exists())
        assertTrue("backup must remain preserved", backup.isDirectory)
        assertEquals(3, Format4Migrator.verifyFormat4(root).threadCount)

        // Case 2: already-promoted Format 4 root + active marker + stale staging + backup -> cleans staging & marker.
        val staleStaging = File(base, "store.migrating-stale9999999").apply { mkdirs(); File(this, "x").writeText("1") }
        val marker2 = Format4SwapMarker.write(root, staleStaging, backup, Format4Migrator::defaultSyncDirectory)
        assertTrue(Format4Migrator.recoverInterruptedSwap(root))
        assertFalse(staleStaging.exists())
        assertFalse(marker2.exists())
        assertTrue(backup.isDirectory)
        assertEquals(3, Format4Migrator.verifyFormat4(root).threadCount)
    }

    @Test
    fun ambiguousNonEmptyRootWithActiveMarkerRefusesWithoutDeletingState() {
        // 1. Stray file in recreated root.
        assertAmbiguousRootRefused("f4-marker-ambig-stray-") { root, _ ->
            assertTrue(root.mkdir())
            File(root, "stray.txt").writeText("unexpected")
        }
        // 2. Fresh empty SQLite DB (user_version=0, application_id=0) in recreated root.
        assertAmbiguousRootRefused("f4-marker-ambig-emptydb-") { root, _ ->
            assertTrue(root.mkdir())
            DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).absolutePath}").use { c ->
                c.createStatement().use { st -> st.execute("CREATE TABLE t (x INTEGER)") }
            }
        }
        // 3. Valid legacy v1 DB at root while backup ALSO exists.
        assertAmbiguousRootRefused("f4-marker-ambig-v1-and-backup-") { root, backup ->
            assertTrue(root.mkdir())
            File(backup, LogSchema.DATABASE).copyTo(File(root, LogSchema.DATABASE))
        }
        // 4. Freshly initialized empty Format 4 DB at root while populated Format 4 staging ALSO exists.
        assertAmbiguousRootRefused("f4-marker-ambig-f4-and-staging-") { root, _ ->
            assertTrue(root.mkdir())
            DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).absolutePath}").use { c ->
                c.createStatement().use { st ->
                    st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
                    st.execute("PRAGMA user_version = ${LogSchema.USER_VERSION}")
                }
            }
        }
    }

    private fun assertAmbiguousRootRefused(prefix: String, populateRoot: (root: File, backup: File) -> Unit) {
        val base = tempDir(prefix)
        val root = File(base, "store")
        createRichV1Store(root)
        val staging = File(base, "store.migrating-valid1234567")
        assertEquals(Format4MigrationStatus.MIGRATED, Format4Migrator.migrate(root, staging).status)
        val backup = File(base, "store.v1-backup-20261214T000020Z")
        val marker = Format4SwapMarker.write(root, staging, backup, Format4Migrator::defaultSyncDirectory)
        assertTrue(root.renameTo(backup))
        populateRoot(root, backup)

        val err = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.recoverInterruptedSwap(root)
        }
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("Ambiguous"))
        assertTrue("staging must be preserved on refusal", staging.isDirectory)
        assertTrue("backup must be preserved on refusal", backup.isDirectory)
        assertTrue("marker must be preserved on refusal", marker.isFile)
    }

    @Test
    fun corruptOrUnreadableStagingAndRootDuringRecoveryRefuseWithoutDeletingState() {
        val base = tempDir("f4-marker-eio-")
        val root = File(base, "store")
        createRichV1Store(root)
        val staging = File(base, "store.migrating-valid1234567")
        assertEquals(Format4MigrationStatus.MIGRATED, Format4Migrator.migrate(root, staging).status)
        val backup = File(base, "store.v1-backup-20261214T000030Z")
        val marker = Format4SwapMarker.write(root, staging, backup, Format4Migrator::defaultSyncDirectory)
        assertTrue(root.renameTo(backup))
        assertTrue(root.mkdir())
        DriverManager.getConnection("jdbc:sqlite:${File(root, LogSchema.DATABASE).absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
                st.execute("PRAGMA user_version = ${LogSchema.USER_VERSION}")
            }
        }
        // 1. Truncated/unreadable-header staging/log.db must STILL refuse as ambiguous (never delete staging).
        File(staging, LogSchema.DATABASE).writeBytes("short".encodeToByteArray())
        val corruptErr = assertThrows(Format4MigrationException::class.java) { Format4Migrator.recoverInterruptedSwap(root) }
        assertTrue(corruptErr.message.orEmpty(), corruptErr.message.orEmpty().contains("Ambiguous"))
        assertTrue(staging.isDirectory && backup.isDirectory && marker.isFile)

        // 2. Unreadable root/log.db must propagate header I/O failure instead of returning null.
        val rootDb = File(root, LogSchema.DATABASE)
        if (rootDb.setReadable(false, false) && !rootDb.canRead()) {
            try {
                val readErr = assertThrows(Format4MigrationException::class.java) { Format4Migrator.recoverInterruptedSwap(root) }
                assertTrue(readErr.message.orEmpty(), readErr.message.orEmpty().contains("Cannot read database header"))
                assertTrue(staging.isDirectory && backup.isDirectory && marker.isFile)
            } finally {
                rootDb.setReadable(true, false)
            }
        }

        // 3. Uninspectable staging dir must fail loudly instead of treating staging/log.db as absent.
        if (staging.setExecutable(false, false) && staging.setReadable(false, false)) {
            try {
                val statErr = assertThrows(Format4MigrationException::class.java) { Format4Migrator.recoverInterruptedSwap(root) }
                assertTrue(statErr.message.orEmpty(), statErr.message.orEmpty().contains("Cannot inspect"))
                assertTrue(backup.isDirectory && marker.isFile)
            } finally {
                staging.setReadable(true, false)
                staging.setExecutable(true, false)
            }
        }
        assertTrue(staging.isDirectory)
    }

    @Test
    fun verifierRejectsUndecodableModelRequestAndRequestHeader() {
        val base = tempDir("f4-bad-req-")
        val badReqRoot = File(base, "bad-model-req")
        createRichV1Store(badReqRoot)
        DriverManager.getConnection("jdbc:sqlite:${File(badReqRoot, LogSchema.DATABASE).absolutePath}").use { c ->
            c.prepareStatement("UPDATE records SET data = ? WHERE id = ?").use { ps ->
                ps.setString(1, """{"purpose":"TURN"}""")
                ps.setLong(2, LogSchema.recordId(1L, 5L))
                ps.executeUpdate()
            }
        }
        val reqErr = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrate(badReqRoot, File(base, "bad-model-req-out"))
        }
        assertTrue(reqErr.message.orEmpty(), reqErr.message.orEmpty().contains("thread-alpha"))
        assertTrue(reqErr.message.orEmpty(), reqErr.message.orEmpty().contains("seq 5"))
        assertNotNull("must preserve decode cause", reqErr.cause)

        val badHdrRoot = File(base, "bad-header")
        createRichV1Store(badHdrRoot)
        DriverManager.getConnection("jdbc:sqlite:${File(badHdrRoot, LogSchema.DATABASE).absolutePath}").use { c ->
            c.prepareStatement("UPDATE records SET data = ? WHERE id = ?").use { ps ->
                ps.setString(1, """{"reason":"INVALID_REASON"}""")
                ps.setLong(2, LogSchema.recordId(1L, 2L))
                ps.executeUpdate()
            }
        }
        val hdrErr = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrate(badHdrRoot, File(base, "bad-header-out"))
        }
        assertTrue(hdrErr.message.orEmpty(), hdrErr.message.orEmpty().contains("thread-alpha"))
        assertTrue(hdrErr.message.orEmpty(), hdrErr.message.orEmpty().contains("seq 2"))
        assertNotNull("must preserve header decode cause", hdrErr.cause)
    }

    @Test
    fun verifierRejectsModelRequestRecordedDigestMismatch() {
        val base = tempDir("f4-bad-digest-")
        val src = File(base, "v1-mismatch")
        createRichV1Store(src)
        val wrongDigest = "0".repeat(64)
        DriverManager.getConnection("jdbc:sqlite:${File(src, LogSchema.DATABASE).absolutePath}").use { c ->
            val current = queryString(c, "SELECT data FROM records WHERE id = ${LogSchema.recordId(1L, 5L)}")!!
            val parsed = Json.parseToJsonElement(current) as JsonObject
            val tampered = JsonObject(parsed + ("digest" to JsonPrimitive(wrongDigest)))
            c.prepareStatement("UPDATE records SET data = ? WHERE id = ?").use { ps ->
                ps.setString(1, tampered.toString())
                ps.setLong(2, LogSchema.recordId(1L, 5L))
                ps.executeUpdate()
            }
        }
        val err = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrate(src, File(base, "v4-mismatch"))
        }
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("thread-alpha"))
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("seq 5"))
        assertTrue(err.message.orEmpty(), err.message.orEmpty().contains("recorded digest"))
        assertFalse(File(base, "v4-mismatch").exists())
    }

    @Test
    fun injectedSyncDirectoryFailureAbortsMigrationAndNeverReportsSuccess() {
        val base = tempDir("f4-syncdir-fail-")
        val root = File(base, "store")
        createRichV1Store(root)
        val beforeBytes = File(root, LogSchema.DATABASE).readBytes()

        // 1. Fail parent sync during staging dir creation.
        val failStaging = AtomicBoolean(true)
        val err1 = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrateInPlaceInternal(
                root = root,
                syncDir = { dir ->
                    if (dir == base && failStaging.getAndSet(false)) {
                        throw IOException("injected staging parent fsync failure")
                    }
                    Format4Migrator.defaultSyncDirectory(dir)
                },
            )
        }
        assertTrue(err1.message.orEmpty(), err1.message.orEmpty().contains("injected staging parent fsync failure"))
        assertTrue(root.isDirectory)
        assertArrayEquals(beforeBytes, File(root, LogSchema.DATABASE).readBytes())
        assertEquals(listOf("store"), base.list().orEmpty().sorted())

        // 2. Fail parent sync during swap phase (after staging creation & verification) -> rolls back cleanly.
        var baseSyncs = 0
        val err2 = assertThrows(Format4MigrationException::class.java) {
            Format4Migrator.migrateInPlaceInternal(
                root = root,
                syncDir = { dir ->
                    if (dir == base && ++baseSyncs == 3) {
                        throw IOException("injected swap backup parent fsync failure")
                    }
                    Format4Migrator.defaultSyncDirectory(dir)
                },
            )
        }
        assertTrue(err2.message.orEmpty(), err2.message.orEmpty().contains("injected swap backup parent fsync failure"))
        assertTrue(root.isDirectory)
        assertArrayEquals(beforeBytes, File(root, LogSchema.DATABASE).readBytes())
        assertEquals(listOf("store"), base.list().orEmpty().sorted())
    }

    private fun killChildMidSwap(root: File, readySignal: File) {
        val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "cc.noharry.agent.migrator.Format4SwapCrashChildKt",
            root.absolutePath,
            readySignal.absolutePath,
        ).redirectErrorStream(true).start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!readySignal.isFile && System.nanoTime() < deadline) {
            if (!process.isAlive) {
                val out = process.inputStream.bufferedReader().readText()
                throw AssertionError("Crash child exited early (code=${process.exitValue()}): $out")
            }
            Thread.sleep(25L)
        }
        assertTrue("timed out waiting for child to pause mid-swap", readySignal.isFile)
        process.destroyForcibly()
        assertTrue("child process did not terminate", process.waitFor(10, TimeUnit.SECONDS))
    }

    private fun createRichV1Store(root: File, walMode: Boolean = false): RichV1Fixture {
        root.mkdirs()
        val db = File(root, LogSchema.DATABASE)
        val hugeText = "v1-multipart-tool-result-" + "Z".repeat(300_000)
        val hugeBytes = hugeText.encodeToByteArray()
        val imgBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47) + ByteArray(512) { (it % 251).toByte() }
        val attBytes = "attachment-content".encodeToByteArray()
        val inline6k = "inline-6k-user-prompt-" + "U".repeat(BLOB_STRING_BYTES + 2_000)
        val shared5k = "shared-between-threads-" + "S".repeat(BLOB_STRING_BYTES + 1_000)
        val betaPrivateBytes = "beta-private-secret".encodeToByteArray()
        val orphanBytes = "unreferenced-orphan-v1-blob".encodeToByteArray()

        val hugeSha = LogSchema.sha256Hex(hugeBytes)
        val imgSha = LogSchema.sha256Hex(imgBytes)
        val attSha = LogSchema.sha256Hex(attBytes)
        val betaPrivateSha = LogSchema.sha256Hex(betaPrivateBytes)
        val orphanSha = LogSchema.sha256Hex(orphanBytes)
        val header = defaultTestHeader()
        val loggedImg = LoggedImage(imgSha, "image/png", imgBytes.size.toLong(), "shot.png", "auto")
        val userMsg = ModelMessage("user", inline6k, images = listOf(ModelImage(imgBytes, "image/png", "shot.png", "auto")))
        val callArgs = """{"query":"${"q".repeat(BLOB_STRING_BYTES + 500)}"}"""
        val reasoning = "thinking-" + "r".repeat(BLOB_STRING_BYTES + 700)
        val assistantMsg = ModelMessage(
            "assistant", "", toolCallId = "c1", toolName = "fetch", toolArgumentsJson = callArgs,
            thinkingSignature = "sig-1", reasoningContent = reasoning,
        )
        val toolMsg = ModelMessage("tool", hugeText, toolCallId = "c1", toolName = "fetch")
        val requestRecord = RequestRebuild.record(RequestPurpose.TURN, 1, 1, header.request(listOf(userMsg)))

        DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { conn ->
            initV1Schema(conn, walMode)
            insertV1Meta(conn)
            insertV1Host(conn, "host-long-delivery-" + "H".repeat(BLOB_STRING_BYTES + 1_000))
            insertV1AlphaThread(
                conn, hugeSha, hugeBytes, imgSha, imgBytes, attSha, attBytes, loggedImg, inline6k, shared5k,
                callArgs, reasoning, header, requestRecord,
            )
            insertV1BetaAndDeletingLogs(conn, shared5k, betaPrivateSha, betaPrivateBytes, orphanSha, orphanBytes)
        }
        return RichV1Fixture(
            hugeSha, hugeBytes, imgSha, imgBytes, betaPrivateSha, betaPrivateBytes, orphanSha,
            expectedAlphaMessages = listOf(userMsg, assistantMsg, toolMsg),
        )
    }

    private fun defaultTestHeader(): RequestHeader = RequestHeader(
        systemParts = listOf("You are a helpful assistant."),
        tools = listOf(ModelTool("fetch", "{}", false, "Fetch data")),
        model = ModelRef("provider", "model-1"),
        promptCacheKey = null,
        toolChoice = null,
        imageView = ImageViewJson(enabled = true, keepNewest = 3, foldStep = null),
        wire = "responses",
    )

    private fun initV1Schema(conn: Connection, walMode: Boolean) {
        conn.createStatement().use { st ->
            st.execute("PRAGMA page_size = 4096")
            st.execute("PRAGMA auto_vacuum = 2")
            if (walMode) st.execute("PRAGMA journal_mode = WAL")
            LEGACY_V1_DDL.forEach(st::execute)
            st.execute("PRAGMA application_id = ${LogSchema.APPLICATION_ID}")
            st.execute("PRAGMA user_version = 1")
        }
    }

    private fun insertV1Meta(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute("INSERT INTO meta(key, value) VALUES('created', '1700000000000')")
            st.execute("INSERT INTO meta(key, value) VALUES('sdk', '0.6.1')")
            st.execute("INSERT INTO meta(key, value) VALUES('epoch', 'v1-epoch')")
        }
    }

    private fun insertV1Host(conn: Connection, hostLong: String) {
        insertLog(conn, 0L, null, 1000L, deleting = false)
        insertRecord(conn, 0L, 0L, 1000L, "host.created", null, """{"createdAt":1000}""")
        insertRecord(
            conn, 0L, 1L, 1010L, "delivery.queued", null,
            obj("key" to "k1", "plugin" to "p1", "shown" to "s", "title" to "t", "forModel" to hostLong).toString(),
        )
    }

    private fun insertV1AlphaThread(
        conn: Connection,
        hugeSha: String,
        hugeBytes: ByteArray,
        imgSha: String,
        imgBytes: ByteArray,
        attSha: String,
        attBytes: ByteArray,
        loggedImg: LoggedImage,
        inline6k: String,
        shared5k: String,
        callArgs: String,
        reasoning: String,
        header: RequestHeader,
        requestRecord: ModelRequestRecord,
    ) {
        insertLog(conn, 1L, "thread-alpha", 2000L, deleting = false)
        insertV1Blob(conn, 1L, hugeSha, hugeBytes)
        insertV1Blob(conn, 1L, imgSha, imgBytes)
        insertV1Blob(conn, 1L, attSha, attBytes)

        val span = SpanRef("s1", "t1")
        val headerRec = RequestHeaderRecord(
            cc.noharry.agent.runtime.log.records.HeaderReason.INITIAL,
            listOf(SystemPart.Text(header.systemParts.single())),
            header.tools.map(LoggedTool::of),
            header.model, header.promptCacheKey, header.toolChoice, header.imageView, header.wire,
        )
        val rows = listOf(
            0L to ("thread.created" to (null to """{"id":"thread-alpha","createdAt":2000,"origin":"USER","options":{"approvalPolicy":"ASK"}}""")),
            1L to ("run.started" to (span to RunStartedRecord.encode(RunStartedRecord(RunKind.MODEL, 1, approvalPolicy = ApprovalPolicy.ASK)).toString())),
            2L to ("request.header" to (span to RequestHeaderRecord.encode(headerRec).toString())),
            3L to ("user.message" to (span to UserMessageRecord.encode(
                UserMessageRecord(
                    text = inline6k,
                    parts = listOf(
                        InputPart.Image(loggedImg),
                        InputPart.Attachment(SessionAttachmentRef(attSha, "text/plain", attBytes.size.toLong(), "note.txt")),
                    ),
                ),
            ).toString())),
            4L to ("message" to (span to MessageRecord.encode(
                MessageRecord(MessageOrigin.INPUT, LoggedMessage("user", LoggedText.Ref(3L), images = listOf(loggedImg))),
            ).toString())),
            5L to ("model.request" to (span to ModelRequestRecord.encode(requestRecord).toString())),
            6L to ("model.block" to (span to ModelBlockRecord.encode(ModelBlockRecord(5L, 0, BlockKind.REASONING, reasoning, "sig-1")).toString())),
            7L to ("tool.call" to (span to ToolCallRecord.encode(ToolCallRecord(5L, 1, "c1", name = "fetch", arguments = callArgs)).toString())),
            8L to ("message" to (span to MessageRecord.encode(
                MessageRecord(
                    MessageOrigin.ROUND,
                    LoggedMessage(
                        "assistant", LoggedText.Inline(""), toolCallId = "c1", toolName = "fetch",
                        args = LoggedText.Ref(7L), signature = "sig-1", reasoning = LoggedText.Ref(6L),
                    ),
                ),
            ).toString())),
            9L to ("tool.result" to (span to """{"callId":"c1","name":"fetch","content":{"${'$'}blob":"$hugeSha","n":${hugeBytes.size}},"ok":true,"durationMs":4,"output":"$shared5k"}""")),
            10L to ("message" to (span to MessageRecord.encode(
                MessageRecord(MessageOrigin.ROUND, LoggedMessage("tool", LoggedText.Ref(9L), toolCallId = "c1", toolName = "fetch")),
            ).toString())),
            11L to ("run.finished" to (span to RunFinishedRecord.encode(
                RunFinishedRecord(TurnStatus.COMPLETED, "done", rounds = 1, toolCalls = 1, usage = LoggedUsage(input = 50, output = 10)),
            ).toString())),
        )
        rows.forEach { (seq, entry) ->
            insertRecord(conn, 1L, seq, 2000L + seq * 10L, entry.first, entry.second.first, entry.second.second)
        }
        // Stale v1 AGH6 snapshot and stale index must NOT be copied to Format 4.
        conn.prepareStatement("INSERT INTO snapshots(log, projection, part, version, seq, from_seq, state) VALUES(1, 'history', 0, 6, 11, 0, ?)").use {
            it.setBytes(1, "AGH6-stale".encodeToByteArray()); it.executeUpdate()
        }
        conn.prepareStatement("INSERT INTO indexes(name, log, seq, state) VALUES('threads', 1, 11, ?)").use {
            it.setBytes(1, """{"stale":true}""".encodeToByteArray()); it.executeUpdate()
        }
    }

    private fun insertV1BetaAndDeletingLogs(
        conn: Connection,
        shared5k: String,
        betaPrivateSha: String,
        betaPrivateBytes: ByteArray,
        orphanSha: String,
        orphanBytes: ByteArray,
    ) {
        insertLog(conn, 2L, "thread-beta", 3000L, deleting = false)
        insertV1Blob(conn, 2L, betaPrivateSha, betaPrivateBytes)
        insertRecord(conn, 2L, 0L, 3000L, "thread.created", null, """{"id":"thread-beta","createdAt":3000,"origin":"USER","options":{"approvalPolicy":"ASK"}}""")
        insertRecord(conn, 2L, 1L, 3010L, "user.message", SpanRef("s2", "t2"), UserMessageRecord.encode(UserMessageRecord(shared5k)).toString())

        // Deleting log 3 with a purged prefix (gap at seq 0..4) + unreferenced orphan blob.
        insertLog(conn, 3L, null, 4000L, deleting = true)
        insertRecord(conn, 3L, 5L, 4050L, "fact", null, """{"ns":"x","kind":"y","body":{}}""", ign = true)
        insertV1Blob(conn, null, orphanSha, orphanBytes)
    }

    private fun insertLog(conn: Connection, logId: Long, thread: String?, created: Long, deleting: Boolean) {
        conn.prepareStatement("INSERT INTO logs(log, thread, created, deleting) VALUES(?, ?, ?, ?)").use { ps ->
            ps.setLong(1, logId)
            if (thread == null) ps.setNull(2, Types.VARCHAR) else ps.setString(2, thread)
            ps.setLong(3, created)
            ps.setInt(4, if (deleting) 1 else 0)
            ps.executeUpdate()
        }
    }

    private fun insertRecord(
        conn: Connection,
        logId: Long,
        seq: Long,
        at: Long,
        type: String,
        span: SpanRef?,
        data: String,
        ign: Boolean = false,
    ) {
        val sql = "INSERT INTO records(id, t, type, span, turn, cause, ign, data) VALUES(?, ?, ?, ?, ?, NULL, ?, ?)"
        conn.prepareStatement(sql).use { ps ->
            ps.setLong(1, LogSchema.recordId(logId, seq))
            ps.setLong(2, at)
            ps.setString(3, type)
            if (span == null) ps.setNull(4, Types.VARCHAR) else ps.setString(4, span.span)
            if (span == null) ps.setNull(5, Types.VARCHAR) else ps.setString(5, span.turn)
            ps.setInt(6, if (ign) 1 else 0)
            ps.setString(7, data)
            ps.executeUpdate()
        }
    }

    private fun insertV1Blob(conn: Connection, logId: Long?, shaHex: String, bytes: ByteArray) {
        val key = LogSchema.shaBytes(shaHex)
        if (logId != null) {
            conn.prepareStatement("INSERT OR IGNORE INTO blob_refs(log, sha256) VALUES(?, ?)").use { ps ->
                ps.setLong(1, logId); ps.setBytes(2, key); ps.executeUpdate()
            }
        }
        LogSchema.parts(bytes).forEachIndexed { part, chunk ->
            conn.prepareStatement("INSERT OR IGNORE INTO blobs(sha256, part, bytes) VALUES(?, ?, ?)").use { ps ->
                ps.setBytes(1, key); ps.setInt(2, part); ps.setBytes(3, chunk); ps.executeUpdate()
            }
        }
    }

    private fun obj(vararg pairs: Pair<String, Any>): JsonObject = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is JsonObject -> v
                is Long -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        },
    )

    private fun queryLong(conn: Connection, sql: String): Long = conn.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> check(rs.next()); rs.getLong(1) }
    }

    private fun queryString(conn: Connection, sql: String): String? = conn.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
    }

    private companion object {
        val LEGACY_V1_DDL = listOf(
            "CREATE TABLE logs (log INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT UNIQUE, created INTEGER NOT NULL, deleting INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE records (id INTEGER PRIMARY KEY, t INTEGER NOT NULL, type TEXT NOT NULL, span TEXT, turn TEXT, cause TEXT, ign INTEGER NOT NULL, data TEXT NOT NULL)",
            "CREATE TABLE blobs (sha256 BLOB NOT NULL, part INTEGER NOT NULL, bytes BLOB NOT NULL, PRIMARY KEY (sha256, part)) WITHOUT ROWID",
            "CREATE TABLE blob_refs (log INTEGER NOT NULL, sha256 BLOB NOT NULL, PRIMARY KEY (log, sha256)) WITHOUT ROWID",
            "CREATE INDEX blob_refs_sha256 ON blob_refs (sha256)",
            "CREATE TABLE snapshots (log INTEGER NOT NULL, projection TEXT NOT NULL, part INTEGER NOT NULL, version INTEGER NOT NULL, seq INTEGER NOT NULL, from_seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (log, projection, part)) WITHOUT ROWID",
            "CREATE TABLE indexes (name TEXT NOT NULL, log INTEGER NOT NULL, seq INTEGER NOT NULL, state BLOB NOT NULL, PRIMARY KEY (name, log)) WITHOUT ROWID",
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID",
        )
    }
}
