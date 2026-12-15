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
 * `serverId` + `origin` payload binding, atomic temp-file replacement, and checked deletion.
 */
internal object McpSecretsStore {
    private const val SECRETS_DIR = "mcp-secrets"
    private const val RECORD_VERSION = 2

    fun secretsDir(context: Context): File = File(context.noBackupFilesDir, SECRETS_DIR)

    fun originFile(context: Context, id: String, origin: String): File =
        File(secretsDir(context), "s_${sha256Hex(id)}_${sha256Hex(origin)}.json")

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

    fun readForEdit(context: Context, id: String, origin: String?): McpSecrets.ReadResult {
        val files = serverFiles(context, id)
            ?: return McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
        val originResult = if (origin != null) readOrigin(context, id, origin) else McpSecrets.ReadResult.Missing
        if (originResult !is McpSecrets.ReadResult.Missing) return originResult
        if (files.isNotEmpty()) {
            return McpSecrets.ReadResult.Unreadable(context.getString(R.string.mcp_secrets_read_failed))
        }
        return McpSecrets.ReadResult.Missing
    }

    fun writeOrigin(context: Context, id: String, origin: String, stored: McpSecrets.Stored): String? {
        val json = encodeRecord(id, origin, stored)
        return try {
            writeAtomically(originFile(context, id, origin), json)
            null
        } catch (_: IOException) {
            context.getString(R.string.mcp_token_save_failed)
        }
    }

    fun readRawBytes(context: Context, id: String, origin: String): ByteArray? =
        originFile(context, id, origin).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

    fun restoreRawBytes(context: Context, id: String, origin: String, bytes: ByteArray?, deleteFile: (File) -> Boolean) {
        val target = originFile(context, id, origin)
        if (bytes == null) {
            runCatching { deleteFile(target) }
        } else {
            runCatching { writeBytesAtomically(target, bytes) }
        }
    }

    fun deleteAll(
        context: Context,
        id: String,
        keepOrigin: String? = null,
        deleteFile: (File) -> Boolean = File::delete,
    ): String? {
        val files = serverFiles(context, id)
            ?: return context.getString(R.string.mcp_secrets_clear_failed)
        val keepName = keepOrigin?.let { originFile(context, id, it).name }
        val targets = files.filterTo(ArrayList()) { it.name != keepName }
        verifiedLegacyForId(context, id)?.let { legacy ->
            if (legacy.name != keepName) targets += legacy
        }
        for (target in targets) {
            if (!target.exists()) continue
            val deleted = runCatching { deleteFile(target) }.getOrDefault(false)
            if (!deleted || target.exists()) {
                return context.getString(R.string.mcp_secrets_clear_failed)
            }
        }
        return null
    }

    private fun verifiedLegacyForId(context: Context, id: String): File? {
        val legacy = legacyFile(context, id)?.takeIf { it.isFile } ?: return null
        val text = runCatching { legacy.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val storedId = (root["serverId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return legacy.takeIf { storedId == id }
    }

    private fun legacyFile(context: Context, id: String): File? {
        val stripped = id.filter { it.isLetterOrDigit() || it == '_' }
        if (stripped.isEmpty()) return null
        return File(secretsDir(context), "$stripped.json")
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
        val storedId = (root["serverId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        val storedOrigin = (root["origin"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        if (storedId != expectedId || storedOrigin != expectedOrigin) return null
        val token = (root["token"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        val headers = parseStringMap(root["headers"]) ?: return null
        val query = parseStringMap(root["query"]) ?: return null
        return McpSecrets.Stored(token, headers, query)
    }

    private fun parseStringMap(element: JsonElement?): Map<String, String>? {
        if (element == null) return emptyMap()
        val obj = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, String>(obj.size)
        for ((key, value) in obj) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
            out[key] = text
        }
        return out
    }

    private fun writeAtomically(target: File, content: String) {
        writeBytesAtomically(target, content.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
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
