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

    data class Rejected(val reason: String, val finding: Finding = text(reason)) : McpSaveResult
}

/** Adds or replaces the server [draft] describes. */
internal fun saveMcpServerDraft(
    context: Context,
    draft: McpServerDraft,
    commitServers: (Context, List<McpServer>) -> Boolean = ::storeMcpServers,
    deleteSecretFile: (File) -> Boolean = File::delete,
): McpSaveResult {
    val servers = loadMcpServers(context)
    val existing = draft.id?.let { id ->
        servers.firstOrNull { it.id == id }
            ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_server_deleted))
    }
    validateMcpDraft(context, draft, existing)?.let { return McpSaveResult.Rejected(it) }
    val headers = parseMcpHeaders(context, draft.headers)
        .getOrElse { return McpSaveResult.Rejected(it.message.orEmpty()) }
    val server = McpServer(
        id = existing?.id ?: draft.preferredId?.takeIf { id -> servers.none { it.id == id } && id !in fixedProviderIds() && id !in packagesToolServers() }
            ?: newMcpServerId(draft.label, servers),
        label = draft.label.trim(),
        kind = draft.kind,
        enabled = existing?.enabled ?: true,
        url = draft.url.trim(),
    )
    val targetOrigin = server.url.canonicalOrigin()
        ?: return McpSaveResult.Rejected(context.getString(R.string.mcp_url_invalid))
    val updatedServers = if (existing == null) servers + server else servers.map { if (it.id == server.id) server else it }
    return persistMcpServerUpdate(context, existing, server, targetOrigin, draft, headers, updatedServers, commitServers, deleteSecretFile)
}

private fun persistMcpServerUpdate(
    context: Context,
    existing: McpServer?,
    server: McpServer,
    targetOrigin: String,
    draft: McpServerDraft,
    headers: Map<String, String>,
    updatedServers: List<McpServer>,
    commitServers: (Context, List<McpServer>) -> Boolean,
    deleteSecretFile: (File) -> Boolean,
): McpSaveResult {
    val token = draft.token.trim()
    val hasNewSecrets = draft.kind == McpServerKind.HTTP && (token.isNotEmpty() || headers.isNotEmpty() || draft.query.isNotEmpty())
    val existingOrigin = existing?.url?.canonicalOrigin()
    val originChanged = existing != null && existingOrigin != targetOrigin
    val currentRead = McpSecrets.readForEdit(context, server.id, existingOrigin)
    if (hasNewSecrets) {
        return persistWithReplacementSecrets(
            context, existing, server, targetOrigin, originChanged, draft, token, headers, currentRead, updatedServers, commitServers, deleteSecretFile,
        )
    }
    if (draft.clearSecrets) {
        McpSecrets.clearChecked(context, server.id, deleteSecretFile)?.let { return McpSaveResult.Rejected(it) }
        return commitOrReject(context, server.id, updatedServers, commitServers)
    }
    if (currentRead is McpSecrets.ReadResult.Unreadable) return McpSaveResult.Rejected(currentRead.reason)
    if (originChanged && currentRead is McpSecrets.ReadResult.Loaded && !currentRead.stored.isEmpty) {
        val refused = finding(FindingCode.MODEL_KEY_TYPE_AGAIN, server.url.urlHost() ?: server.url)
        return McpSaveResult.Rejected(refused.logText(), refused)
    }
    return commitOrReject(context, server.id, updatedServers, commitServers)
}

private fun persistWithReplacementSecrets(
    context: Context,
    existing: McpServer?,
    server: McpServer,
    targetOrigin: String,
    originChanged: Boolean,
    draft: McpServerDraft,
    token: String,
    headers: Map<String, String>,
    currentRead: McpSecrets.ReadResult,
    updatedServers: List<McpServer>,
    commitServers: (Context, List<McpServer>) -> Boolean,
    deleteSecretFile: (File) -> Boolean,
): McpSaveResult {
    // Cross-origin edits never carry over unreplaced old token, header or query secrets.
    val kept = when {
        existing == null || draft.clearSecrets || originChanged -> McpSecrets.Stored()
        currentRead is McpSecrets.ReadResult.Unreadable -> return McpSaveResult.Rejected(currentRead.reason)
        currentRead is McpSecrets.ReadResult.Loaded -> currentRead.stored
        else -> McpSecrets.Stored()
    }
    val secrets = McpSecrets.Stored(
        token.ifEmpty { kept.token },
        headers.ifEmpty { kept.headers },
        draft.query.ifEmpty { kept.query },
    )
    McpSecrets.validate(context, secrets)?.let { return McpSaveResult.Rejected(it) }
    val sameOriginExisting = existing != null && !originChanged
    val previousBytes = if (sameOriginExisting) McpSecrets.readRawBytes(context, server.id, targetOrigin) else null
    McpSecrets.saveForOrigin(context, server.id, targetOrigin, secrets)?.let { return McpSaveResult.Rejected(it) }
    if (!commitServers(context, updatedServers)) {
        McpSecrets.rollbackOriginWrite(context, server.id, targetOrigin, previousBytes, deleteSecretFile)
        return McpSaveResult.Rejected(context.getString(R.string.mcp_token_save_failed))
    }
    McpSecrets.clearOtherOrigins(context, server.id, keepOrigin = targetOrigin, deleteFile = deleteSecretFile)
    return McpSaveResult.Saved(server.id)
}

private fun commitOrReject(
    context: Context,
    serverId: String,
    updatedServers: List<McpServer>,
    commitServers: (Context, List<McpServer>) -> Boolean,
): McpSaveResult = if (commitServers(context, updatedServers)) {
    McpSaveResult.Saved(serverId)
} else {
    McpSaveResult.Rejected(context.getString(R.string.mcp_token_save_failed))
}

/** Removes a server and its stored token. */
internal fun deleteMcpServerConfig(context: Context, id: String): Boolean {
    val servers = loadMcpServers(context)
    if (servers.none { it.id == id && it.deletable }) return false
    if (!storeMcpServers(context, servers.filterNot { it.id == id })) return false
    McpSecrets.clear(context, id)
    return true
}

/** False when [id] is not a configured server. */
internal fun setMcpServerEnabled(context: Context, id: String, enabled: Boolean): Boolean {
    val servers = loadMcpServers(context)
    if (servers.none { it.id == id }) return false
    return storeMcpServers(context, servers.map { if (it.id == id) it.copy(enabled = enabled) else it })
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

private fun storeMcpServers(context: Context, servers: List<McpServer>): Boolean {
    val json = buildJsonArray {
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
    }
    return context.getSharedPreferences(MCP_SERVER_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SERVERS, json.toString())
        .commit()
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

    internal fun readForEdit(context: Context, id: String, origin: String?): ReadResult =
        synchronized(ioLock) { McpSecretsStore.readForEdit(context, id, origin) }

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
    internal fun saveForOrigin(context: Context, id: String, origin: String, stored: Stored): String? {
        validate(context, stored)?.let { return it }
        return synchronized(ioLock) {
            McpSecretsStore.writeOrigin(context, id, origin, stored)?.let { return@synchronized it }
            bumpGeneration(id)
            null
        }
    }

    internal fun readRawBytes(context: Context, id: String, origin: String): ByteArray? =
        synchronized(ioLock) { McpSecretsStore.readRawBytes(context, id, origin) }

    internal fun rollbackOriginWrite(
        context: Context,
        id: String,
        origin: String,
        previousBytes: ByteArray?,
        deleteFile: (File) -> Boolean = File::delete,
    ) = synchronized(ioLock) {
        McpSecretsStore.restoreRawBytes(context, id, origin, previousBytes, deleteFile)
        bumpGeneration(id)
    }

    internal fun clearOtherOrigins(
        context: Context,
        id: String,
        keepOrigin: String,
        deleteFile: (File) -> Boolean = File::delete,
    ) = synchronized(ioLock) {
        McpSecretsStore.deleteAll(context, id, keepOrigin = keepOrigin, deleteFile = deleteFile)
    }

    internal fun clearChecked(
        context: Context,
        id: String,
        deleteFile: (File) -> Boolean = File::delete,
    ): String? = synchronized(ioLock) {
        McpSecretsStore.deleteAll(context, id, keepOrigin = null, deleteFile = deleteFile)?.let { return@synchronized it }
        bumpGeneration(id)
        null
    }

    fun clear(context: Context, id: String) {
        clearChecked(context, id)
    }

    /** What a request to the server carries: its headers, and `Authorization: Bearer` when a token is set. */
    fun requestHeaders(context: Context, id: String): Map<String, String> = headersFrom(read(context, id))

    /** The query parameters a request to the server adds to its address. */
    fun requestQuery(context: Context, id: String): Map<String, String> = read(context, id).query

    internal fun secretFileForTest(context: Context, id: String, url: String): File =
        McpSecretsStore.originFile(context, id, requireNotNull(url.canonicalOrigin()) { "Invalid origin for $url" })

    private fun readForOrigin(context: Context, id: String, origin: String): Stored = synchronized(ioLock) {
        (McpSecretsStore.readOrigin(context, id, origin) as? ReadResult.Loaded)?.stored ?: Stored()
    }

    private fun configuredOrigin(context: Context, id: String): String? =
        loadMcpServers(context).firstOrNull { it.id == id }?.url?.canonicalOrigin()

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
