package cc.noharry.agent.mcp.auth

import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.forStrictSingleAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Resolves OAuth 2.1 client identity according to MCP priority order:
 * 1. Pre-configured [McpOAuthConfig.clientId]
 * 2. Client ID Metadata Documents ([McpOAuthConfig.clientMetadataDocumentUrl] when AS advertises
 *    `client_id_metadata_document_supported == true`)
 * 3. RFC 7591 Dynamic Client Registration (DCR) fallback via `registration_endpoint`, persisted in
 *    [SecretStore] keyed by `(issuer, redirectUri)`
 */
class OAuthClientRegistrar(
    http: HttpTransport,
    private val secretStore: SecretStore,
    private val nowMillis: () -> Long = { KitClock.currentTimeMillis() },
) {
    private val http = http.forStrictSingleAttempt()

    /** Resolves client credentials for [asMetadata] following the 3-tier priority order. */
    suspend fun resolveClient(
        config: McpOAuthConfig,
        asMetadata: AuthorizationServerMetadata,
    ): OAuthClientCredentials {
        config.clientId?.trim()?.takeIf(String::isNotEmpty)?.let { configuredId ->
            return OAuthClientCredentials(
                clientId = configuredId,
                clientSecret = config.clientSecret,
                tokenEndpointAuthMethod = if (config.clientSecret != null) AUTH_METHOD_POST else AUTH_METHOD_NONE,
                source = OAuthClientSource.PRECONFIGURED,
            )
        }
        resolveClientIdMetadataDocument(config, asMetadata)?.let { return it }
        return resolveOrRegisterDynamicClient(config, asMetadata)
    }

    /** Loads a previously persisted DCR client record for `(issuer, redirectUri)` if still valid. */
    suspend fun loadPersistedRegistration(issuer: String, redirectUri: String): OAuthClientCredentials? {
        val raw = secretStore.get(dcrStorageKey(issuer, redirectUri)) ?: return null
        val obj = parseOAuthJsonObject(raw) ?: return null
        val clientId = obj.optString("client_id")?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val expiresAtSec = obj["client_secret_expires_at"]?.jsonPrimitive?.longOrNull
        if (expiresAtSec != null && expiresAtSec > 0L && expiresAtSec * MILLIS_PER_SECOND <= nowMillis()) {
            return null
        }
        return OAuthClientCredentials(
            clientId = clientId,
            clientSecret = obj.optString("client_secret")?.takeIf(String::isNotEmpty),
            tokenEndpointAuthMethod = obj.optString("token_endpoint_auth_method") ?: AUTH_METHOD_NONE,
            source = OAuthClientSource.DYNAMIC_REGISTRATION,
        )
    }

    /** Removes a persisted DCR client registration for `(issuer, redirectUri)`. */
    suspend fun clearPersistedRegistration(issuer: String, redirectUri: String) {
        secretStore.delete(dcrStorageKey(issuer, redirectUri))
    }

    private fun resolveClientIdMetadataDocument(
        config: McpOAuthConfig,
        asMetadata: AuthorizationServerMetadata,
    ): OAuthClientCredentials? {
        val documentUrl = config.clientMetadataDocumentUrl?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (!asMetadata.clientIdMetadataDocumentSupported) return null
        val validatedUrl = try {
            McpResourceUri.requireHttpsUrl(documentUrl, "Client metadata document URL")
        } catch (error: IllegalArgumentException) {
            throw McpOAuthException(
                code = OAuthErrorCode.INSECURE_ENDPOINT,
                message = error.message ?: "Client metadata document URL must be a valid HTTPS URL with path.",
                cause = error,
            )
        }
        return OAuthClientCredentials(
            clientId = validatedUrl,
            clientSecret = null,
            tokenEndpointAuthMethod = AUTH_METHOD_NONE,
            source = OAuthClientSource.CLIENT_ID_METADATA_DOCUMENT,
        )
    }

    private suspend fun resolveOrRegisterDynamicClient(
        config: McpOAuthConfig,
        asMetadata: AuthorizationServerMetadata,
    ): OAuthClientCredentials {
        loadPersistedRegistration(asMetadata.issuer, config.redirectUri)?.let { return it }
        val registrationEndpoint = asMetadata.registrationEndpoint?.trim()?.takeIf(String::isNotEmpty)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.REGISTRATION_FAILED,
                message = "No pre-configured clientId, usable Client ID Metadata Document, or registration_endpoint " +
                    "is available for issuer '${asMetadata.issuer}'.",
            )
        val secureEndpoint = requireSecureOAuthUrl(registrationEndpoint, "Dynamic client registration endpoint")
        val registered = executeDynamicRegistration(secureEndpoint, config)
        persistRegistration(asMetadata.issuer, config.redirectUri, registered)
        return registered.credentials
    }

    private suspend fun executeDynamicRegistration(
        registrationEndpoint: String,
        config: McpOAuthConfig,
    ): PersistedDcrResult {
        val payload = buildJsonObject {
            put("client_name", config.clientName)
            put("redirect_uris", buildJsonArray { add(JsonPrimitive(config.redirectUri)) })
            put("grant_types", buildJsonArray {
                add(JsonPrimitive("authorization_code"))
                add(JsonPrimitive("refresh_token"))
            })
            put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
            put("token_endpoint_auth_method", AUTH_METHOD_NONE)
        }.toString()
        val response = try {
            http.execute(
                HttpRequest(
                    method = "POST",
                    url = registrationEndpoint,
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Accept" to "application/json",
                    ),
                    body = payload.encodeToByteArray(),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw McpOAuthException(
                code = OAuthErrorCode.REGISTRATION_FAILED,
                message = "Dynamic client registration request failed: ${error.message ?: error::class.simpleName}",
                cause = error,
            )
        }
        return parseRegistrationResponse(response.statusCode, response.body.decodeToString())
    }

    private fun parseRegistrationResponse(statusCode: Int, body: String): PersistedDcrResult {
        val obj = parseOAuthJsonObject(body)
        if (statusCode !in HTTP_OK_MIN..HTTP_OK_MAX) {
            val err = obj?.optString("error")
            val desc = obj?.optString("error_description")
            val detail = listOfNotNull(err, desc).joinToString(": ").ifEmpty { "HTTP $statusCode" }
            throw McpOAuthException(
                code = OAuthErrorCode.REGISTRATION_FAILED,
                message = "Dynamic client registration rejected ($detail).",
                oauthError = err,
            )
        }
        val clientId = obj?.optString("client_id")?.trim()?.takeIf(String::isNotEmpty)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.REGISTRATION_FAILED,
                message = "Dynamic client registration response did not include 'client_id'.",
            )
        val secret = obj.optString("client_secret")?.takeIf(String::isNotEmpty)
        val authMethod = obj.optString("token_endpoint_auth_method")
            ?: if (secret != null) AUTH_METHOD_POST else AUTH_METHOD_NONE
        val expiresAt = obj["client_secret_expires_at"]?.jsonPrimitive?.longOrNull
        return PersistedDcrResult(
            credentials = OAuthClientCredentials(
                clientId = clientId,
                clientSecret = secret,
                tokenEndpointAuthMethod = authMethod,
                source = OAuthClientSource.DYNAMIC_REGISTRATION,
            ),
            clientSecretExpiresAt = expiresAt,
        )
    }

    private suspend fun persistRegistration(
        issuer: String,
        redirectUri: String,
        registered: PersistedDcrResult,
    ) {
        val json = buildJsonObject {
            put("client_id", registered.credentials.clientId)
            registered.credentials.clientSecret?.let { put("client_secret", it) }
            registered.credentials.tokenEndpointAuthMethod?.let { put("token_endpoint_auth_method", it) }
            registered.clientSecretExpiresAt?.let { put("client_secret_expires_at", it) }
        }.toString()
        secretStore.put(dcrStorageKey(issuer, redirectUri), json)
    }

    private data class PersistedDcrResult(
        val credentials: OAuthClientCredentials,
        val clientSecretExpiresAt: Long?,
    )

    companion object {
        const val AUTH_METHOD_NONE = "none"
        const val AUTH_METHOD_POST = "client_secret_post"
        const val AUTH_METHOD_BASIC = "client_secret_basic"
        private const val DCR_KEY_PREFIX = "mcp.oauth.dcr.v1"

        /** Canonical [SecretStore] key for persisted RFC 7591 DCR credentials keyed by `(issuer, redirectUri)`. */
        fun dcrStorageKey(issuer: String, redirectUri: String): String =
            "$DCR_KEY_PREFIX|iss=${percentEncode(issuer.trim())}|redir=${percentEncode(redirectUri.trim())}"
    }
}

private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val MILLIS_PER_SECOND = 1000L
