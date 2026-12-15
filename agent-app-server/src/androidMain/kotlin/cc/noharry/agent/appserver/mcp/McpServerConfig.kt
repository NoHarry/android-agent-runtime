package cc.noharry.agent.appserver.mcp
import android.content.Context
import cc.noharry.agent.appserver.R
import cc.noharry.agent.appserver.model.canonicalOrigin
import cc.noharry.agent.appserver.model.urlHost
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.logText
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.server.AppServer
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** The configured servers; none before the first one is added. */
@cc.noharry.agent.appserver.AppServerPluginApi
fun loadMcpServers(context: Context): List<McpServer> {
    val stored = context.getSharedPreferences(MCP_SERVER_PREFS, Context.MODE_PRIVATE).getString(KEY_SERVERS, null)
    return stored?.let(::parseMcpServers).orEmpty()
}

internal sealed interface McpSaveResult {
    data class Saved(val id: String) : McpSaveResult

    data class CleanupFailed(val id: String, val reason: String, val finding: Finding = text(reason)) : McpSaveResult

    data class Rejected(val reason: String, val finding: Finding = text(reason)) : McpSaveResult
}

internal sealed interface McpDeleteResult {
    data object Deleted : McpDeleteResult

    data object NotFound : McpDeleteResult

    data class Failed(val reason: String, val finding: Finding = text(reason)) : McpDeleteResult
}

internal sealed interface McpToggleResult {
    data class Updated(val server: McpServer) : McpToggleResult

    data object Missing : McpToggleResult

    data class Failed(val reason: String, val finding: Finding = text(reason)) : McpToggleResult
}

private data class McpUpdateContext(
    val existing: McpServer?,
    val server: McpServer,
    val targetOrigin: String,
    val draft: McpServerDraft,
    val headers: Map<String, String>,
    val previousRaw: String?,
    val updatedServers: List<McpServer>,
    val allServerIds: Set<String>,
    val commitServers: (Context, List<McpServer>) -> Boolean,
    val restoreRawServers: (Context, String?) -> Boolean,
    val deleteSecretFile: (File) -> Boolean,
    val writeSecretBytes: (File, ByteArray) -> Unit,
)

/** Adds or replaces the server [draft] describes. */
internal fun saveMcpServerDraft(
    context: Context,
    draft: McpServerDraft,
    commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    deleteSecretFile: (File) -> Boolean = File::delete,
    writeSecretBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    restoreRawServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
): McpSaveResult {
    val previousRaw = readRawMcpServersPreference(context)
    val servers = previousRaw?.let(::parseMcpServers).orEmpty()
    val existing = draft.id?.let { id ->
        servers.firstOrNull { it.id == id }
            ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_server_deleted))
    }
    validateMcpDraft(context, draft, existing)?.let { return McpSaveResult.Rejected(it) }
    val headers = parseMcpHeaders(context, draft.headers)
        .getOrElse { return McpSaveResult.Rejected(it.message.orEmpty()) }
    val server = McpServer(
        id = existing?.id ?: draft.preferredId?.takeIf { id ->
            id.isNotEmpty() && servers.none { it.id == id } && id !in fixedProviderIds() && id !in packagesToolServers()
        } ?: newMcpServerId(draft.label, servers),
        label = draft.label.trim(),
        kind = draft.kind,
        enabled = existing?.enabled ?: true,
        url = draft.url.trim(),
    )
    val targetOrigin = server.url.canonicalOrigin()
        ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_url_invalid))
    val updatedServers = if (existing == null) servers + server else servers.map { if (it.id == server.id) server else it }
    val allServerIds = (servers.map { it.id } + server.id).toSet()
    val update = McpUpdateContext(
        existing, server, targetOrigin, draft, headers, previousRaw, updatedServers, allServerIds,
        commitServers, restoreRawServers, deleteSecretFile, writeSecretBytes,
    )
    return persistMcpServerUpdate(context, update)
}

private fun persistMcpServerUpdate(context: Context, update: McpUpdateContext): McpSaveResult {
    val token = update.draft.token.trim()
    val hasNewSecrets = update.draft.kind == McpServerKind.HTTP &&
        (token.isNotEmpty() || update.headers.isNotEmpty() || update.draft.query.isNotEmpty())
    val existingOrigin = update.existing?.url?.canonicalOrigin()
    val originChanged = update.existing != null && existingOrigin != update.targetOrigin
    val currentRead = McpSecrets.readForEdit(context, update.server.id, existingOrigin, update.allServerIds)
    if (hasNewSecrets) {
        return persistWithReplacementSecrets(context, update, originChanged, token, currentRead)
    }
    if (update.draft.clearSecrets) {
        return persistWithExplicitClear(context, update)
    }
    return persistWithoutSecretMutation(context, update, originChanged, currentRead)
}

private fun persistWithExplicitClear(context: Context, update: McpUpdateContext): McpSaveResult {
    val serverId = update.server.id
    val backups = McpSecrets.captureAllBackups(context, serverId, update.allServerIds)
        ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_secrets_clear_failed))
    val attempt = McpSecrets.clearCheckedWithDeleted(context, serverId, update.deleteSecretFile, update.allServerIds)
    if (attempt.error != null) {
        val rollbackError = restoreDeletedSubset(
            context, serverId, backups, attempt.deletedFiles, update.deleteSecretFile, update.writeSecretBytes,
        )
        McpToolCatalogs.invalidate(serverId)
        return McpSaveResult.Rejected(rollbackError ?: attempt.error)
    }
    if (!update.commitServers(context, update.updatedServers)) {
        val reason = rollbackFailedServerCommit(context, serverId, update.previousRaw, update.restoreRawServers) {
            McpSecrets.rollbackBackups(context, serverId, backups, update.deleteSecretFile, update.writeSecretBytes)
        }
        return McpSaveResult.Rejected(reason)
    }
    McpHttpClients.close(serverId)
    return McpSaveResult.Saved(serverId)
}

private fun persistWithoutSecretMutation(
    context: Context,
    update: McpUpdateContext,
    originChanged: Boolean,
    currentRead: McpSecrets.ReadResult,
): McpSaveResult {
    when (currentRead) {
        is McpSecrets.ReadResult.Unreadable -> return McpSaveResult.Rejected(currentRead.reason)
        is McpSecrets.ReadResult.LegacyMigrationRequired -> {
            val finding = if (originChanged) {
                finding(FindingCode.MODEL_KEY_TYPE_AGAIN, update.server.url.urlHost() ?: update.server.url)
            } else {
                text(currentRead.reason)
            }
            return McpSaveResult.Rejected(currentRead.reason, finding)
        }
        is McpSecrets.ReadResult.Loaded -> {
            if (originChanged && !currentRead.stored.isEmpty) {
                val refused = finding(FindingCode.MODEL_KEY_TYPE_AGAIN, update.server.url.urlHost() ?: update.server.url)
                return McpSaveResult.Rejected(refused.logText(), refused)
            }
        }
        McpSecrets.ReadResult.Missing -> Unit
    }
    return commitOrReject(context, update)
}

private fun persistWithReplacementSecrets(
    context: Context,
    update: McpUpdateContext,
    originChanged: Boolean,
    token: String,
    currentRead: McpSecrets.ReadResult,
): McpSaveResult {
    val serverId = update.server.id
    // Cross-origin edits and unverified legacy records never carry over unreplaced old token, header or query secrets.
    val kept = when {
        update.existing == null || update.draft.clearSecrets || originChanged -> McpSecrets.Stored()
        currentRead is McpSecrets.ReadResult.LegacyMigrationRequired -> McpSecrets.Stored()
        currentRead is McpSecrets.ReadResult.Unreadable -> return McpSaveResult.Rejected(currentRead.reason)
        currentRead is McpSecrets.ReadResult.Loaded -> currentRead.stored
        else -> McpSecrets.Stored()
    }
    val secrets = McpSecrets.Stored(
        token.ifEmpty { kept.token },
        update.headers.ifEmpty { kept.headers },
        update.draft.query.ifEmpty { kept.query },
    )
    McpSecrets.validate(context, secrets)?.let { return McpSaveResult.Rejected(it) }
    val backup = McpSecrets.captureOriginBackup(context, serverId, update.targetOrigin)
        ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_token_save_failed))
    McpSecrets.saveForOrigin(context, serverId, update.targetOrigin, secrets, update.writeSecretBytes)
        ?.let { return McpSaveResult.Rejected(it) }
    if (!update.commitServers(context, update.updatedServers)) {
        val reason = rollbackFailedServerCommit(
            context, serverId, update.previousRaw, update.restoreRawServers,
            failureMessageRes = R.string.mcp_token_save_failed,
        ) {
            McpSecrets.rollbackOriginWrite(
                context, serverId, update.targetOrigin, backup.bytes, update.deleteSecretFile, update.writeSecretBytes,
            )
        }
        return McpSaveResult.Rejected(reason)
    }
    McpHttpClients.close(serverId)
    val cleanupError = McpSecrets.clearOtherOrigins(
        context, serverId, keepOrigin = update.targetOrigin, deleteFile = update.deleteSecretFile,
        configuredServerIds = update.allServerIds,
    )
    if (cleanupError != null) {
        return McpSaveResult.CleanupFailed(serverId, context.getString(R.string.mcp_secrets_old_origin_cleanup_failed))
    }
    return McpSaveResult.Saved(serverId)
}

private fun restoreDeletedSubset(
    context: Context,
    serverId: String,
    backups: List<McpSecretsStore.FileBackup>,
    deletedFiles: List<File>,
    deleteSecretFile: (File) -> Boolean,
    writeSecretBytes: (File, ByteArray) -> Unit,
): String? {
    if (deletedFiles.isEmpty()) return null
    val deletedPaths = deletedFiles.mapTo(HashSet()) { it.path }
    val toRestore = backups.filter { it.file.path in deletedPaths }
    return McpSecrets.rollbackBackups(context, serverId, toRestore, deleteSecretFile, writeSecretBytes)
}

private fun commitOrReject(context: Context, update: McpUpdateContext): McpSaveResult =
    if (update.commitServers(context, update.updatedServers)) {
        McpSaveResult.Saved(update.server.id)
    } else {
        McpSaveResult.Rejected(
            rollbackFailedServerCommit(context, update.server.id, update.previousRaw, update.restoreRawServers),
        )
    }

private fun rollbackFailedServerCommit(
    context: Context,
    serverId: String,
    previousRaw: String?,
    restoreRawServers: (Context, String?) -> Boolean,
    failureMessageRes: Int = R.string.mcp_server_save_failed,
    rollbackSecrets: () -> String? = { null },
): String {
    val prefsRestored = runCatching { restoreRawServers(context, previousRaw) }.getOrDefault(false)
    val secretsRollbackError = rollbackSecrets()
    McpToolCatalogs.invalidate(serverId)
    return when {
        secretsRollbackError != null -> secretsRollbackError
        !prefsRestored -> context.getString(R.string.mcp_server_rollback_failed)
        else -> context.getString(failureMessageRes)
    }
}

/** Removes a server and its stored credentials, checking and reporting deletion or rollback failures. */
internal fun deleteMcpServerChecked(
    context: Context,
    id: String,
    commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    deleteSecretFile: (File) -> Boolean = File::delete,
    writeSecretBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    restoreRawServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
): McpDeleteResult {
    val previousRaw = readRawMcpServersPreference(context)
    val servers = previousRaw?.let(::parseMcpServers).orEmpty()
    if (servers.none { it.id == id && it.deletable }) return McpDeleteResult.NotFound
    val configuredIds = servers.mapTo(HashSet()) { it.id }
    val backups = McpSecrets.captureAllBackups(context, id, configuredIds)
        ?: return McpDeleteResult.Failed(context.getString(R.string.mcp_secrets_clear_failed))
    val attempt = McpSecrets.clearCheckedWithDeleted(context, id, deleteSecretFile, configuredIds)
    if (attempt.error != null) {
        val rollbackError = restoreDeletedSubset(context, id, backups, attempt.deletedFiles, deleteSecretFile, writeSecretBytes)
        McpToolCatalogs.invalidate(id)
        return McpDeleteResult.Failed(rollbackError ?: attempt.error)
    }
    if (!commitServers(context, servers.filterNot { it.id == id })) {
        val reason = rollbackFailedServerCommit(context, id, previousRaw, restoreRawServers) {
            McpSecrets.rollbackBackups(context, id, backups, deleteSecretFile, writeSecretBytes)
        }
        return McpDeleteResult.Failed(reason)
    }
    McpHttpClients.close(id)
    return McpDeleteResult.Deleted
}

/** Removes a server and its stored token. */
internal fun deleteMcpServerConfig(
    context: Context,
    id: String,
    commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    deleteSecretFile: (File) -> Boolean = File::delete,
    writeSecretBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    restoreRawServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
): Boolean = deleteMcpServerChecked(context, id, commitServers, deleteSecretFile, writeSecretBytes, restoreRawServers) is McpDeleteResult.Deleted

/** Persists [enabled] for the configured server [id], rolling back preferences and reporting failures explicitly. */
internal fun setMcpServerEnabled(
    context: Context,
    id: String,
    enabled: Boolean,
    commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    restoreRawServers: (Context, String?) -> Boolean = ::restoreRawMcpServersPreference,
): McpToggleResult {
    val previousRaw = readRawMcpServersPreference(context)
    val servers = previousRaw?.let(::parseMcpServers).orEmpty()
    val current = servers.firstOrNull { it.id == id } ?: return McpToggleResult.Missing
    val updated = current.copy(enabled = enabled)
    val nextServers = servers.map { if (it.id == id) updated else it }
    if (!commitServers(context, nextServers)) {
        val reason = rollbackFailedServerCommit(context, id, previousRaw, restoreRawServers)
        return McpToggleResult.Failed(reason)
    }
    return McpToggleResult.Updated(updated)
}

internal fun validateMcpDraft(context: Context, draft: McpServerDraft, existing: McpServer?): String? = when {
    draft.label.isBlank() -> context.getString(R.string.mcp_name_required)
    draft.label.trim().length > MAX_LABEL_CHARS -> context.getString(R.string.mcp_name_too_long, MAX_LABEL_CHARS)
    else -> validateMcpUrl(context, draft.url.trim())
}

private fun validateMcpUrl(context: Context, url: String): String? {
    val uri = try {
        URI(url)
    } catch (_: URISyntaxException) {
        return context.getString(R.string.mcp_url_invalid)
    }
    return when {
        uri.scheme !in setOf("http", "https") -> context.getString(R.string.mcp_url_scheme)
        uri.host.isNullOrBlank() -> context.getString(R.string.mcp_url_no_host)
        // network_security_config.xml permits cleartext only on loopback (a PC server through adb reverse).
        uri.scheme == "http" && uri.host !in LOOPBACK_MCP_HOSTS ->
            context.getString(R.string.mcp_url_http_loopback_only)
        url.canonicalOrigin() == null -> context.getString(R.string.mcp_url_invalid)
        else -> null
    }
}

private val LOOPBACK_MCP_HOSTS = setOf("127.0.0.1", "localhost")

/** `Name: value` per line. Names the client sets itself (content type, session, protocol version) are refused. */
internal fun parseMcpHeaders(context: Context, text: String): Result<Map<String, String>> = runCatching {
    text.lines().map(String::trim).filter(String::isNotEmpty).associate { line ->
        val name = line.substringBefore(':', "").trim()
        val value = line.substringAfter(':', "").trim()
        require(HEADER_NAME.matches(name) && value.isNotEmpty()) { context.getString(R.string.mcp_header_format, line) }
        require(name.lowercase() !in RESERVED_HEADERS) { context.getString(R.string.mcp_header_reserved, name) }
        name to value
    }
}

/**
 * A short ascii id from [label] (letters and digits only, so it is one group in the prompt), unique in [servers] and
 * none that an installed plugin package's tools go by ([packagesToolServers]).
 */
internal fun newMcpServerId(label: String, servers: List<McpServer>, packages: Set<String> = packagesToolServers()): String {
    val base = label.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(MAX_ID_CHARS).ifEmpty { "mcp" }
    val taken = servers.map { it.id }.toSet() + fixedProviderIds() + packages
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base$it" }.first { it !in taken }
}

internal fun encodeMcpServers(servers: List<McpServer>): String = buildJsonArray {
    servers.forEach { server ->
        add(
            buildJsonObject {
                put("id", server.id)
                put("label", server.label)
                put("kind", server.kind.name)
                put("enabled", server.enabled)
                put("url", server.url)
            },
        )
    }
}.toString()

internal fun storeMcpServers(context: Context, servers: List<McpServer>): Boolean =
    context.getSharedPreferences(MCP_SERVER_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SERVERS, encodeMcpServers(servers))
        .commit()

private fun readRawMcpServersPreference(context: Context): String? =
    context.getSharedPreferences(MCP_SERVER_PREFS, Context.MODE_PRIVATE).getString(KEY_SERVERS, null)

internal fun restoreRawMcpServersPreference(context: Context, previousRaw: String?): Boolean {
    val editor = context.getSharedPreferences(MCP_SERVER_PREFS, Context.MODE_PRIVATE).edit()
    if (previousRaw == null) editor.remove(KEY_SERVERS) else editor.putString(KEY_SERVERS, previousRaw)
    return editor.commit()
}

internal fun parseMcpServers(text: String): List<McpServer>? {
    val array = try {
        Json.parseToJsonElement(text) as? JsonArray
    } catch (_: SerializationException) {
        null
    } ?: return null
    return array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val field = { name: String -> (item[name] as? JsonPrimitive)?.contentOrNull.orEmpty() }
        McpServer(
            id = field("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null,
            label = field("label"),
            kind = McpServerKind.entries.firstOrNull { it.name == field("kind") } ?: return@mapNotNull null,
            enabled = (item["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
            url = field("url"),
        )
    }
}

/**
 * A standard server's bearer token, request headers and address keys, which may hold keys: kept out of settings, in
 * no-backup storage, and never shown again, logged or uploaded. The rows only say that some are set.
 */
@cc.noharry.agent.appserver.AppServerPluginApi
object McpSecrets {
    internal data class Stored(
        val token: String = "",
        val headers: Map<String, String> = emptyMap(),
        /** Query parameters added to the address on each request (高德 and 滴滴 take their key this way). */
        val query: Map<String, String> = emptyMap(),
    ) {
        val isEmpty: Boolean get() = token.isEmpty() && headers.isEmpty() && query.isEmpty()
    }

    internal data class CredentialSnapshot(
        val serverId: String,
        val origin: String,
        val generation: Long,
        val headers: Map<String, String>,
        val query: Map<String, String>,
    )

    internal sealed interface ReadResult {
        data object Missing : ReadResult
        data class Loaded(val stored: Stored) : ReadResult
        data class LegacyMigrationRequired(
            val reason: String,
            val colliding: Boolean,
            val stored: Stored,
        ) : ReadResult
        data class Unreadable(val reason: String) : ReadResult
    }

    private val ioLock = Any()
    private val generations = ConcurrentHashMap<String, AtomicLong>()

    internal fun generationOf(id: String): Long = generations[id]?.get() ?: 0L

    internal fun read(context: Context, id: String): Stored {
        val origin = configuredOrigin(context, id) ?: return Stored()
        return readForOrigin(context, id, origin)
    }

    internal fun readForServer(context: Context, id: String, url: String): Stored {
        val origin = url.canonicalOrigin() ?: return Stored()
        return readForOrigin(context, id, origin)
    }

    internal fun readForEdit(
        context: Context,
        id: String,
        origin: String?,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): ReadResult = synchronized(ioLock) { McpSecretsStore.readForEdit(context, id, origin, configuredServerIds) }

    internal fun inspectForServer(
        context: Context,
        id: String,
        url: String,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): ReadResult = readForEdit(context, id, url.canonicalOrigin(), configuredServerIds)

    internal fun snapshotForServer(context: Context, id: String, url: String): CredentialSnapshot = synchronized(ioLock) {
        val origin = url.canonicalOrigin()
        val generation = generationOf(id)
        val stored = if (origin != null) {
            (McpSecretsStore.readOrigin(context, id, origin) as? ReadResult.Loaded)?.stored ?: Stored()
        } else {
            Stored()
        }
        CredentialSnapshot(
            serverId = id,
            origin = origin.orEmpty(),
            generation = generation,
            headers = headersFrom(stored),
            query = LinkedHashMap(stored.query),
        )
    }

    internal fun validate(context: Context, stored: Stored): String? {
        if (stored.token.any(Char::isWhitespace)) return context.getString(R.string.mcp_token_spaces)
        if (stored.query.values.any { value -> value.any(Char::isWhitespace) }) {
            return context.getString(R.string.mcp_key_spaces)
        }
        return null
    }

    /** Returns why it could not be saved, or null. */
    internal fun saveForOrigin(
        context: Context,
        id: String,
        origin: String,
        stored: Stored,
        writeBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    ): String? {
        validate(context, stored)?.let { return it }
        return synchronized(ioLock) {
            McpSecretsStore.writeOrigin(context, id, origin, stored, writeBytes)?.let { return@synchronized it }
            bumpGeneration(id)
            null
        }
    }

    internal fun readRawBytes(context: Context, id: String, origin: String): ByteArray? =
        synchronized(ioLock) { McpSecretsStore.readRawBytes(context, id, origin) }

    internal fun captureOriginBackup(context: Context, id: String, origin: String): McpSecretsStore.FileBackup? =
        synchronized(ioLock) { McpSecretsStore.captureOriginBackup(context, id, origin) }

    internal fun captureAllBackups(
        context: Context,
        id: String,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): List<McpSecretsStore.FileBackup>? =
        synchronized(ioLock) { McpSecretsStore.captureAllBackups(context, id, configuredServerIds) }

    internal fun rollbackOriginWrite(
        context: Context,
        id: String,
        origin: String,
        previousBytes: ByteArray?,
        deleteFile: (File) -> Boolean = File::delete,
        writeBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    ): String? {
        val error = synchronized(ioLock) {
            val result = McpSecretsStore.restoreRawBytes(context, id, origin, previousBytes, deleteFile, writeBytes)
            bumpGeneration(id)
            result
        }
        McpHttpClients.close(id)
        return error
    }

    internal fun rollbackBackups(
        context: Context,
        id: String,
        backups: List<McpSecretsStore.FileBackup>,
        deleteFile: (File) -> Boolean = File::delete,
        writeBytes: (File, ByteArray) -> Unit = McpSecretsStore::writeBytesAtomically,
    ): String? {
        val error = synchronized(ioLock) {
            val result = McpSecretsStore.restoreBackups(context, backups, deleteFile, writeBytes)
            bumpGeneration(id)
            result
        }
        McpHttpClients.close(id)
        return error
    }

    internal fun clearOtherOrigins(
        context: Context,
        id: String,
        keepOrigin: String,
        deleteFile: (File) -> Boolean = File::delete,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): String? {
        val error = synchronized(ioLock) {
            val result = McpSecretsStore.deleteAll(context, id, keepOrigin = keepOrigin, deleteFile = deleteFile, configuredServerIds = configuredServerIds)
            bumpGeneration(id)
            result
        }
        McpHttpClients.close(id)
        return error
    }

    internal fun clearCheckedWithDeleted(
        context: Context,
        id: String,
        deleteFile: (File) -> Boolean = File::delete,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): McpSecretsStore.DeleteAttempt {
        val attempt = synchronized(ioLock) {
            val result = McpSecretsStore.deleteAllChecked(context, id, keepOrigin = null, deleteFile = deleteFile, configuredServerIds = configuredServerIds)
            bumpGeneration(id)
            result
        }
        McpHttpClients.close(id)
        return attempt
    }

    internal fun clearChecked(
        context: Context,
        id: String,
        deleteFile: (File) -> Boolean = File::delete,
        configuredServerIds: Set<String> = configuredServerIds(context),
    ): String? = clearCheckedWithDeleted(context, id, deleteFile, configuredServerIds).error

    fun clear(context: Context, id: String) {
        clearChecked(context, id)
    }

    /** What a request to the server carries: its headers, and `Authorization: Bearer` when a token is set. */
    fun requestHeaders(context: Context, id: String): Map<String, String> = headersFrom(read(context, id))

    /** The query parameters a request to the server adds to its address. */
    fun requestQuery(context: Context, id: String): Map<String, String> = read(context, id).query

    internal fun secretFileForTest(context: Context, id: String, url: String): File =
        McpSecretsStore.originFile(context, id, requireNotNull(url.canonicalOrigin()) { "Invalid origin for $url" })

    internal fun legacyFileForTest(context: Context, id: String): File =
        requireNotNull(McpSecretsStore.legacyFile(context, id)) { "No legacy filename for $id" }

    private fun readForOrigin(context: Context, id: String, origin: String): Stored = synchronized(ioLock) {
        (McpSecretsStore.readOrigin(context, id, origin) as? ReadResult.Loaded)?.stored ?: Stored()
    }

    private fun configuredOrigin(context: Context, id: String): String? =
        loadMcpServers(context).firstOrNull { it.id == id }?.url?.canonicalOrigin()

    private fun configuredServerIds(context: Context): Set<String> =
        loadMcpServers(context).mapTo(HashSet()) { it.id }

    private fun headersFrom(stored: Stored): Map<String, String> {
        val auth = stored.token.takeIf { it.isNotEmpty() && stored.headers.keys.none { it.equals(AUTHORIZATION, true) } }
        return stored.headers + listOfNotNull(auth?.let { AUTHORIZATION to "Bearer $it" })
    }

    private fun bumpGeneration(id: String): Long =
        generations.computeIfAbsent(id) { AtomicLong(0L) }.incrementAndGet()
}

private const val MCP_SERVER_PREFS = "app_server_mcp_servers"
private const val KEY_SERVERS = "servers"
private const val AUTHORIZATION = "Authorization"
private const val MAX_LABEL_CHARS = 40
private const val MAX_ID_CHARS = 24
private val HEADER_NAME = Regex("""[A-Za-z0-9!#$%&'*+.^_`|~-]+""")
private val RESERVED_HEADERS = setOf("content-type", "accept", "mcp-session-id", "mcp-protocol-version", "content-length", "host")

/** The tool server names installed plugin packages' tools go by: a server the person adds takes none of them. */
private fun packagesToolServers(): Set<String> = AppServer.packages?.toolServerNames.orEmpty()
