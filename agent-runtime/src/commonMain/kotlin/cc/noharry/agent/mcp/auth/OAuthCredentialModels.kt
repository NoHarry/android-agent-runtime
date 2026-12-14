package cc.noharry.agent.mcp.auth

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Categorized failure reasons raised during MCP OAuth 2.1 discovery, registration, or token exchange. */
enum class OAuthErrorCode {
    INSECURE_ENDPOINT,
    DISCOVERY_FAILED,
    RESOURCE_MISMATCH,
    ISSUER_MISMATCH,
    PKCE_UNSUPPORTED,
    REGISTRATION_FAILED,
    AUTHORIZATION_DENIED,
    STATE_MISMATCH,
    TOKEN_EXCHANGE_FAILED,
    TOKEN_REFRESH_FAILED,
}

/**
 * Exception thrown by OAuth 2.1 discovery, registration, and token components.
 * Sensitive secret strings are redacted from [message].
 */
class McpOAuthException(
    val code: OAuthErrorCode,
    message: String,
    val oauthError: String? = null,
    cause: Throwable? = null,
) : Exception(OAuthSecretRedactor.redact(message), cause)

/**
 * Redacts OAuth bearer tokens, refresh tokens, client secrets, PKCE verifiers, and authorization codes
 * before text is surfaced in exception messages or logs.
 */
object OAuthSecretRedactor {
    private val bearerPattern = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
    private val jsonSecretPattern = Regex(
        """(?i)"(access_token|refresh_token|client_secret|code_verifier|id_token)"\s*:\s*"[^"]*"""",
    )
    private val formSecretPattern = Regex(
        """(?i)\b(access_token|refresh_token|client_secret|code_verifier|code)=[^&\s]+""",
    )

    fun redact(text: String, secrets: Collection<String?> = emptyList()): String {
        var sanitized = text
        for (secret in secrets) {
            if (!secret.isNullOrEmpty()) {
                sanitized = sanitized.replace(secret, REDACTED)
            }
        }
        sanitized = bearerPattern.replace(sanitized, "Bearer $REDACTED")
        sanitized = jsonSecretPattern.replace(sanitized) { match ->
            "\"${match.groupValues[1]}\":\"$REDACTED\""
        }
        sanitized = formSecretPattern.replace(sanitized) { match ->
            "${match.groupValues[1]}=$REDACTED"
        }
        return sanitized
    }

    const val REDACTED = "<redacted>"
}

/**
 * Credential binding key scoping stored OAuth tokens to `(issuer, canonicalResource, clientId, account, grantedScopes)`.
 *
 * [storageKey] canonicalizes the resource URI and sorts granted scopes so equivalent bindings always
 * resolve to the exact same key while isolating distinct issuers, resources, clients, accounts, and scope sets.
 */
data class OAuthCredentialKey(
    val issuer: String,
    val canonicalResource: String,
    val clientId: String,
    val account: String = DEFAULT_ACCOUNT,
    val grantedScopes: Set<String> = emptySet(),
) {
    /** Returns a normalized copy with canonical resource URI, trimmed identifiers, and sorted non-blank scopes. */
    fun normalized(): OAuthCredentialKey = OAuthCredentialKey(
        issuer = issuer.trim(),
        canonicalResource = normalizeResourceOrTrim(canonicalResource),
        clientId = clientId.trim(),
        account = account.trim().ifEmpty { DEFAULT_ACCOUNT },
        grantedScopes = normalizeScopes(grantedScopes),
    )

    /** Canonical, collision-free storage key incorporating sorted scopes and canonical resource URI. */
    fun storageKey(): String {
        val norm = normalized()
        val sortedScopes = norm.grantedScopes.sorted().joinToString(" ")
        return buildString {
            append(TOKEN_KEY_PREFIX)
            append("|iss=").append(percentEncode(norm.issuer))
            append("|res=").append(percentEncode(norm.canonicalResource))
            append("|cid=").append(percentEncode(norm.clientId))
            append("|acct=").append(percentEncode(norm.account))
            append("|scopes=").append(percentEncode(sortedScopes))
        }
    }

    /** Resource + account lock/index binding identifier independent of granted scopes. */
    fun resourceAccountBindingKey(): String = resourceAccountKey(canonicalResource, account)

    companion object {
        const val DEFAULT_ACCOUNT = "default"
        private const val TOKEN_KEY_PREFIX = "mcp.oauth.token.v1"
        private const val BINDING_KEY_PREFIX = "mcp.oauth.binding.v1"

        internal fun resourceAccountKey(resource: String, account: String): String {
            val normRes = normalizeResourceOrTrim(resource)
            val normAcct = account.trim().ifEmpty { DEFAULT_ACCOUNT }
            return "$BINDING_KEY_PREFIX|res=${percentEncode(normRes)}|acct=${percentEncode(normAcct)}"
        }

        internal fun normalizeScopes(scopes: Set<String>): Set<String> =
            scopes.asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toList()
                .sorted()
                .toSet()

        private fun normalizeResourceOrTrim(resource: String): String = try {
            McpResourceUri.canonicalize(resource)
        } catch (_: IllegalArgumentException) {
            resource.trim()
        }
    }
}

/**
 * Persisted OAuth 2.1 token record bound to a specific [issuer], canonical [resource], and [clientId].
 * [toString] always redacts [accessToken] and [refreshToken].
 */
data class OAuthTokenRecord(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochMillis: Long? = null,
    val tokenType: String = McpAuthChallenge.SCHEME_BEARER,
    val grantedScopes: Set<String> = emptySet(),
    val issuer: String,
    val resource: String,
    val clientId: String,
) {
    /** True when the token is already expired or will expire within [skewMillis]. */
    fun isExpiredOrExpiring(nowEpochMillis: Long, skewMillis: Long = 0L): Boolean =
        expiresAtEpochMillis != null && nowEpochMillis + skewMillis >= expiresAtEpochMillis

    /** Formats the HTTP `Authorization` header value (always using `Bearer` for bearer tokens). */
    fun toAuthorizationHeader(): String {
        val scheme = if (tokenType.equals(McpAuthChallenge.SCHEME_BEARER, ignoreCase = true) || tokenType.isBlank()) {
            McpAuthChallenge.SCHEME_BEARER
        } else {
            tokenType.trim()
        }
        return "$scheme $accessToken"
    }

    /** Derives the matching [OAuthCredentialKey] for [account]. */
    fun credentialKey(account: String = OAuthCredentialKey.DEFAULT_ACCOUNT): OAuthCredentialKey =
        OAuthCredentialKey(
            issuer = issuer,
            canonicalResource = resource,
            clientId = clientId,
            account = account,
            grantedScopes = grantedScopes,
        )

    /** Serializes this record as JSON for persistence in [SecretStore]. */
    fun toStorageJson(): String = buildJsonObject {
        put("accessToken", accessToken)
        refreshToken?.let { put("refreshToken", it) }
        expiresAtEpochMillis?.let { put("expiresAtEpochMillis", it) }
        put("tokenType", tokenType)
        put("grantedScopes", buildJsonArray { grantedScopes.sorted().forEach { add(JsonPrimitive(it)) } })
        put("issuer", issuer)
        put("resource", resource)
        put("clientId", clientId)
    }.toString()

    override fun toString(): String =
        "OAuthTokenRecord(accessToken=${OAuthSecretRedactor.REDACTED}, " +
            "refreshToken=${if (refreshToken != null) OAuthSecretRedactor.REDACTED else "null"}, " +
            "expiresAtEpochMillis=$expiresAtEpochMillis, tokenType=$tokenType, " +
            "grantedScopes=${grantedScopes.sorted()}, issuer=$issuer, resource=$resource, clientId=$clientId)"

    companion object {
        fun fromStorageJson(raw: String): OAuthTokenRecord? {
            val obj = parseOAuthJsonObject(raw) ?: return null
            val accessToken = obj.optString("accessToken")?.takeIf(String::isNotBlank) ?: return null
            val issuer = obj.optString("issuer")?.takeIf(String::isNotBlank) ?: return null
            val resource = obj.optString("resource")?.takeIf(String::isNotBlank) ?: return null
            val clientId = obj.optString("clientId")?.takeIf(String::isNotBlank) ?: return null
            return OAuthTokenRecord(
                accessToken = accessToken,
                refreshToken = obj.optString("refreshToken")?.takeIf(String::isNotBlank),
                expiresAtEpochMillis = obj["expiresAtEpochMillis"]?.jsonPrimitive?.longOrNull,
                tokenType = obj.optString("tokenType")?.takeIf(String::isNotBlank) ?: McpAuthChallenge.SCHEME_BEARER,
                grantedScopes = obj.optStringSet("grantedScopes"),
                issuer = issuer,
                resource = resource,
                clientId = clientId,
            )
        }
    }
}

/** How the OAuth `client_id` was resolved according to MCP OAuth 2.1 priority. */
enum class OAuthClientSource {
    PRECONFIGURED,
    CLIENT_ID_METADATA_DOCUMENT,
    DYNAMIC_REGISTRATION,
}

/** Resolved OAuth client identity and optional client secret. Redacts [clientSecret] in [toString]. */
data class OAuthClientCredentials(
    val clientId: String,
    val clientSecret: String? = null,
    val tokenEndpointAuthMethod: String? = null,
    val source: OAuthClientSource = OAuthClientSource.PRECONFIGURED,
) {
    override fun toString(): String =
        "OAuthClientCredentials(clientId=$clientId, " +
            "clientSecret=${if (clientSecret != null) OAuthSecretRedactor.REDACTED else "null"}, " +
            "tokenEndpointAuthMethod=$tokenEndpointAuthMethod, source=$source)"
}

/**
 * Configuration for [McpOAuth2Provider].
 * [toString] redacts [clientSecret].
 */
data class McpOAuthConfig(
    val redirectUri: String,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val clientMetadataDocumentUrl: String? = null,
    val clientName: String = DEFAULT_CLIENT_NAME,
    val defaultScopes: Set<String> = emptySet(),
    val account: String = OAuthCredentialKey.DEFAULT_ACCOUNT,
    val tokenRefreshSkewMillis: Long = DEFAULT_TOKEN_REFRESH_SKEW_MILLIS,
    val maxStepUpAttempts: Int = DEFAULT_MAX_STEP_UP_ATTEMPTS,
    val allowInteractiveAuth: Boolean = true,
    val preferredAuthorizationServer: String? = null,
) {
    init {
        require(redirectUri.isNotBlank()) { "redirectUri must not be blank." }
        require(tokenRefreshSkewMillis >= 0L) { "tokenRefreshSkewMillis must be non-negative." }
        require(maxStepUpAttempts >= 0) { "maxStepUpAttempts must be non-negative." }
    }

    override fun toString(): String =
        "McpOAuthConfig(redirectUri=$redirectUri, clientId=$clientId, " +
            "clientSecret=${if (clientSecret != null) OAuthSecretRedactor.REDACTED else "null"}, " +
            "clientMetadataDocumentUrl=$clientMetadataDocumentUrl, clientName=$clientName, " +
            "defaultScopes=${defaultScopes.sorted()}, account=$account, " +
            "tokenRefreshSkewMillis=$tokenRefreshSkewMillis, maxStepUpAttempts=$maxStepUpAttempts, " +
            "allowInteractiveAuth=$allowInteractiveAuth, preferredAuthorizationServer=$preferredAuthorizationServer)"

    companion object {
        const val DEFAULT_CLIENT_NAME = "Android Agent Runtime"
        const val DEFAULT_TOKEN_REFRESH_SKEW_MILLIS = 60_000L
        const val DEFAULT_MAX_STEP_UP_ATTEMPTS = 2
    }
}

/** Interactive OAuth 2.1 authorization request handed to [OAuthAuthorizationLauncher]. */
data class OAuthAuthorizationRequest(
    val authorizationUrl: String,
    val redirectUri: String,
    val state: String,
    val issuer: String,
    val resource: String,
    val clientId: String,
    val scopes: Set<String>,
)

/** Result returned by [OAuthAuthorizationLauncher] after redirect callback capture. Redacts [code] in [toString]. */
data class OAuthAuthorizationCallback(
    val code: String? = null,
    val state: String? = null,
    val error: String? = null,
    val errorDescription: String? = null,
) {
    override fun toString(): String =
        "OAuthAuthorizationCallback(code=${if (code != null) OAuthSecretRedactor.REDACTED else "null"}, " +
            "state=$state, error=$error, errorDescription=$errorDescription)"

    companion object {
        /** Parses an OAuth redirect URI (or query string) into an [OAuthAuthorizationCallback]. */
        fun fromRedirectUri(redirectUri: String): OAuthAuthorizationCallback {
            val params = parseQueryParameters(redirectUri)
            return OAuthAuthorizationCallback(
                code = params["code"],
                state = params["state"],
                error = params["error"],
                errorDescription = params["error_description"],
            )
        }
    }
}

/**
 * Host-provided interactive browser/CustomTabs/ASWebAuthenticationSession launcher for OAuth 2.1 authorization.
 * Never invoked when `McpAuthContext.interactive == false` or `McpOAuthConfig.allowInteractiveAuth == false`.
 */
fun interface OAuthAuthorizationLauncher {
    suspend fun authorize(request: OAuthAuthorizationRequest): OAuthAuthorizationCallback
}

internal fun parseOAuthJsonObject(raw: String): JsonObject? = try {
    Json.parseToJsonElement(raw) as? JsonObject
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun JsonObject.optString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.optBoolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

internal fun JsonObject.optStringList(key: String): List<String> {
    val array = this[key] as? JsonArray ?: return emptyList()
    return array.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull }
}

internal fun JsonObject.optStringSet(key: String): Set<String> = optStringList(key).toSet()
