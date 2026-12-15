package cc.noharry.agent.appserver.mcp

import android.content.Context
import cc.noharry.agent.appserver.R
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Low-level file storage for [McpSecrets]: collision-resistant per-(serverId, origin) filenames, explicit
 * `serverId` + `origin` payload binding, legacy format detection, atomic temp-file replacement, and checked rollback/deletion.
 */
internal object McpSecretsStore {
    private const val SECRETS_DIR = "mcp-secrets"
    private const val RECORD_VERSION = 2

    internal data class FileBackup(
        val file: File,
        val bytes: ByteArray?,
    )

    internal data class DeleteAttempt(
        val error: String?,
        val deletedFiles: List<File>,
    )

    private sealed interface LegacyFileKind {
        data class V2Matched(val stored: McpSecrets.Stored) : LegacyFileKind
        data object V2OriginMismatch : LegacyFileKind
        data object V2OtherServer : LegacyFileKind
        data class PreviousFormat(val stored: McpSecrets.Stored) : LegacyFileKind
        data object Unreadable : LegacyFileKind
    }

    fun secretsDir(context: Context): File = File(context.noBackupFilesDir, SECRETS_DIR)

    fun originFile(context: Context, id: String, origin: String): File =
        File(secretsDir(context), "s_${sha256Hex(id)}_${sha256Hex(origin)}.json")

    fun legacyKey(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' }

    fun legacyFile(context: Context, id: String): File? {
        val stripped = legacyKey(id)
        if (stripped.isEmpty()) return null
        return File(secretsDir(context), "$stripped.json")
    }

    fun isLegacyFilenameColliding(id: String, configuredServerIds: Set<String>): Boolean {
        val key = legacyKey(id)
        if (key.isEmpty()) return false
        return (configuredServerIds + id).count { legacyKey(it) == key } >= 2
    }

    fun serverFiles(context: Context, id: String): List<File>? {
        val dir = secretsDir(context)
        if (!dir.exists()) return emptyList()
        if (!dir.isDirectory) return null
        val listed = dir.listFiles() ?: return null
        val prefix = "s_${sha256Hex(id)}_"
        val exact = "s_${sha256Hex(id)}.json"
        return listed.filter { file ->
            (file.name.startsWith(prefix) && file.name.endsWith(".json")) || file.name == exact
        }
    }

    fun readOrigin(context: Context, id: String, origin: String): McpSecrets.ReadResult {
        val primary = originFile(context, id, origin)
        if (primary.exists()) {
            val parsed = parseRecord(primary, expectedId = id, expectedOrigin = origin)
            return if (parsed != null) {
                McpSecrets.ReadResult.Loaded(parsed)
            } else {
                McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
            }
        }
        val legacy = legacyFile(context, id)?.takeIf { it.exists() }
        if (legacy != null) {
            val parsed = parseRecord(legacy, expectedId = id, expectedOrigin = origin)
            if (parsed != null) return McpSecrets.ReadResult.Loaded(parsed)
        }
        return McpSecrets.ReadResult.Missing
    }

    fun readForEdit(
        context: Context,
        id: String,
        origin: String?,
        configuredServerIds: Set<String> = emptySet(),
    ): McpSecrets.ReadResult {
        val files = serverFiles(context, id)
            ?: return McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
        if (origin != null) {
            val primary = originFile(context, id, origin)
            if (primary.exists()) {
                val parsed = parseRecord(primary, expectedId = id, expectedOrigin = origin)
                return if (parsed != null) {
                    McpSecrets.ReadResult.Loaded(parsed)
                } else {
                    McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
                }
            }
        }
        if (files.isNotEmpty()) {
            return McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
        }
        val legacy = legacyFile(context, id)?.takeIf { it.exists() } ?: return McpSecrets.ReadResult.Missing
        return inspectLegacyForEdit(context, legacy, id, origin, configuredServerIds)
    }

    fun writeOrigin(
        context: Context,
        id: String,
        origin: String,
        stored: McpSecrets.Stored,
        writeBytes: (File, ByteArray) -> Unit = ::writeBytesAtomically,
    ): String? {
        val json = encodeRecord(id, origin, stored)
        return try {
            writeBytes(originFile(context, id, origin), json.toByteArray(Charsets.UTF_8))
            null
        } catch (_: IOException) {
            context.getString(R.string.mcp_token_save_failed)
        }
    }

    fun readRawBytes(context: Context, id: String, origin: String): ByteArray? =
        originFile(context, id, origin).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

    fun captureOriginBackup(context: Context, id: String, origin: String): FileBackup? {
        val target = originFile(context, id, origin)
        if (!target.exists()) return FileBackup(target, null)
        if (!target.isFile) return null
        val bytes = runCatching { target.readBytes() }.getOrNull() ?: return null
        return FileBackup(target, bytes)
    }

    fun captureAllBackups(
        context: Context,
        id: String,
        configuredServerIds: Set<String> = emptySet(),
    ): List<FileBackup>? {
        val targets = collectDeleteTargets(context, id, keepOrigin = null, configuredServerIds = configuredServerIds)
            ?: return null
        val backups = ArrayList<FileBackup>(targets.size)
        for (target in targets) {
            if (!target.exists()) continue
            if (!target.isFile) return null
            val bytes = runCatching { target.readBytes() }.getOrNull() ?: return null
            backups += FileBackup(target, bytes)
        }
        return backups
    }

    fun restoreRawBytes(
        context: Context,
        id: String,
        origin: String,
        bytes: ByteArray?,
        deleteFile: (File) -> Boolean = File::delete,
        writeBytes: (File, ByteArray) -> Unit = ::writeBytesAtomically,
    ): String? = restoreFileBackup(
        context = context,
        backup = FileBackup(originFile(context, id, origin), bytes),
        deleteFile = deleteFile,
        writeBytes = writeBytes,
    )

    fun restoreBackups(
        context: Context,
        backups: List<FileBackup>,
        deleteFile: (File) -> Boolean = File::delete,
        writeBytes: (File, ByteArray) -> Unit = ::writeBytesAtomically,
    ): String? {
        var firstError: String? = null
        for (backup in backups) {
            val error = restoreFileBackup(context, backup, deleteFile, writeBytes)
            if (error != null && firstError == null) firstError = error
        }
        return firstError
    }

    fun deleteAllChecked(
        context: Context,
        id: String,
        keepOrigin: String? = null,
        deleteFile: (File) -> Boolean = File::delete,
        configuredServerIds: Set<String> = emptySet(),
    ): DeleteAttempt {
        val targets = collectDeleteTargets(context, id, keepOrigin, configuredServerIds)
            ?: return DeleteAttempt(context.getString(R.string.mcp_secrets_clear_failed), emptyList())
        val deletedFiles = ArrayList<File>(targets.size)
        for (target in targets) {
            if (!target.exists()) continue
            val deleted = runCatching { deleteFile(target) }.getOrDefault(false)
            if (!deleted || target.exists()) {
                return DeleteAttempt(context.getString(R.string.mcp_secrets_clear_failed), deletedFiles)
            }
            deletedFiles += target
        }
        return DeleteAttempt(null, deletedFiles)
    }

    fun deleteAll(
        context: Context,
        id: String,
        keepOrigin: String? = null,
        deleteFile: (File) -> Boolean = File::delete,
        configuredServerIds: Set<String> = emptySet(),
    ): String? = deleteAllChecked(context, id, keepOrigin, deleteFile, configuredServerIds).error

    internal fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val dir = target.parentFile ?: throw IOException("Missing secrets directory")
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IOException("Could not create secrets directory")
        }
        val temp = File.createTempFile(".mcp-secret-", ".tmp", dir)
        try {
            temp.writeBytes(bytes)
            moveAtomically(temp, target)
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }

    private fun restoreFileBackup(
        context: Context,
        backup: FileBackup,
        deleteFile: (File) -> Boolean,
        writeBytes: (File, ByteArray) -> Unit,
    ): String? {
        val target = backup.file
        return if (backup.bytes == null) {
            if (!target.exists()) {
                null
            } else {
                val deleted = runCatching { deleteFile(target) }.getOrDefault(false)
                if (deleted && !target.exists()) null else context.getString(R.string.mcp_secrets_rollback_failed)
            }
        } else {
            val restored = runCatching { writeBytes(target, backup.bytes) }.isSuccess
            if (restored && target.isFile) null else context.getString(R.string.mcp_secrets_rollback_failed)
        }
    }

    private fun collectDeleteTargets(
        context: Context,
        id: String,
        keepOrigin: String?,
        configuredServerIds: Set<String>,
    ): List<File>? {
        val files = serverFiles(context, id) ?: return null
        val keepName = keepOrigin?.let { originFile(context, id, it).name }
        val targets = files.filterTo(ArrayList()) { it.name != keepName }
        removableLegacyForId(context, id, configuredServerIds)?.let { legacy ->
            if (legacy.name != keepName && targets.none { it.name == legacy.name }) targets += legacy
        }
        return targets
    }

    private fun removableLegacyForId(context: Context, id: String, configuredServerIds: Set<String>): File? {
        val legacy = legacyFile(context, id)?.takeIf { it.exists() } ?: return null
        val colliding = isLegacyFilenameColliding(id, configuredServerIds)
        return when (inspectLegacyFile(legacy, expectedId = id, expectedOrigin = null)) {
            is LegacyFileKind.V2Matched, LegacyFileKind.V2OriginMismatch -> legacy
            LegacyFileKind.V2OtherServer -> null
            is LegacyFileKind.PreviousFormat, LegacyFileKind.Unreadable -> legacy.takeIf { !colliding }
        }
    }

    private fun inspectLegacyForEdit(
        context: Context,
        legacy: File,
        id: String,
        origin: String?,
        configuredServerIds: Set<String>,
    ): McpSecrets.ReadResult {
        val colliding = isLegacyFilenameColliding(id, configuredServerIds)
        return when (val kind = inspectLegacyFile(legacy, expectedId = id, expectedOrigin = origin)) {
            is LegacyFileKind.V2Matched -> McpSecrets.ReadResult.Loaded(kind.stored)
            LegacyFileKind.V2OriginMismatch -> McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
            LegacyFileKind.V2OtherServer -> McpSecrets.ReadResult.Missing
            is LegacyFileKind.PreviousFormat -> {
                if (kind.stored.isEmpty) {
                    McpSecrets.ReadResult.Missing
                } else {
                    val reason = if (colliding) {
                        context.getString(R.string.mcp_secrets_ambiguous_legacy)
                    } else {
                        context.getString(R.string.mcp_secrets_migration_required)
                    }
                    McpSecrets.ReadResult.LegacyMigrationRequired(reason, colliding, kind.stored)
                }
            }
            LegacyFileKind.Unreadable -> McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
        }
    }

    private fun inspectLegacyFile(file: File, expectedId: String, expectedOrigin: String?): LegacyFileKind {
        if (!file.isFile) return LegacyFileKind.Unreadable
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return LegacyFileKind.Unreadable
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return LegacyFileKind.Unreadable
        if ("serverId" in root || "origin" in root || "version" in root) {
            return inspectV2LegacyRoot(root, expectedId, expectedOrigin)
        }
        return parsePreviousFormatRoot(root)?.let(LegacyFileKind::PreviousFormat) ?: LegacyFileKind.Unreadable
    }

    private fun inspectV2LegacyRoot(root: JsonObject, expectedId: String, expectedOrigin: String?): LegacyFileKind {
        val storedId = stringPrimitive(root["serverId"]) ?: return LegacyFileKind.Unreadable
        if (storedId != expectedId) return LegacyFileKind.V2OtherServer
        val storedOrigin = stringPrimitive(root["origin"]) ?: return LegacyFileKind.Unreadable
        val stored = parseV2Payload(root) ?: return LegacyFileKind.Unreadable
        return if (expectedOrigin != null && storedOrigin == expectedOrigin) {
            LegacyFileKind.V2Matched(stored)
        } else {
            LegacyFileKind.V2OriginMismatch
        }
    }

    private fun parsePreviousFormatRoot(root: JsonObject): McpSecrets.Stored? {
        if ("token" !in root && "headers" !in root && "query" !in root) return null
        val token = if ("token" in root) stringPrimitive(root["token"]) ?: return null else ""
        val headers = parseStringMap(root["headers"]) ?: return null
        val query = parseStringMap(root["query"]) ?: return null
        return McpSecrets.Stored(token, headers, query)
    }

    private fun encodeRecord(id: String, origin: String, stored: McpSecrets.Stored): String = buildJsonObject {
        put("version", RECORD_VERSION)
        put("serverId", id)
        put("origin", origin)
        put("token", stored.token)
        put("headers", JsonObject(stored.headers.mapValues { JsonPrimitive(it.value) }))
        put("query", JsonObject(stored.query.mapValues { JsonPrimitive(it.value) }))
    }.toString()

    private fun parseRecord(file: File, expectedId: String, expectedOrigin: String): McpSecrets.Stored? {
        if (!file.isFile) return null
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val storedId = stringPrimitive(root["serverId"]) ?: return null
        val storedOrigin = stringPrimitive(root["origin"]) ?: return null
        if (storedId != expectedId || storedOrigin != expectedOrigin) return null
        return parseV2Payload(root)
    }

    private fun parseV2Payload(root: JsonObject): McpSecrets.Stored? {
        val token = stringPrimitive(root["token"]) ?: return null
        val headers = parseStringMap(root["headers"]) ?: return null
        val query = parseStringMap(root["query"]) ?: return null
        return McpSecrets.Stored(token, headers, query)
    }

    private fun stringPrimitive(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun parseStringMap(element: JsonElement?): Map<String, String>? {
        if (element == null) return emptyMap()
        val obj = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, String>(obj.size)
        for ((key, value) in obj) {
            val text = stringPrimitive(value) ?: return null
            out[key] = text
        }
        return out
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
