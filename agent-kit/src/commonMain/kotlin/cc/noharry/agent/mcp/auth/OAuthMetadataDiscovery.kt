package cc.noharry.agent.mcp.auth

import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.forStrictSingleAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Parsed RFC 9728 OAuth 2.0 Protected Resource Metadata document. */
data class ProtectedResourceMetadata(
    val resource: String,
    val authorizationServers: List<String>,
    val scopesSupported: Set<String> = emptySet(),
    val bearerMethodsSupported: List<String> = emptyList(),
    val resourceName: String? = null,
    val metadataUrl: String = "",
)

/** Parsed RFC 8414 / OpenID Connect Discovery 1.0 Authorization Server Metadata document. */
data class AuthorizationServerMetadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String? = null,
    val revocationEndpoint: String? = null,
    val scopesSupported: Set<String> = emptySet(),
    val codeChallengeMethodsSupported: Set<String>? = null,
    val clientIdMetadataDocumentSupported: Boolean = false,
    val grantTypesSupported: Set<String> = emptySet(),
    val tokenEndpointAuthMethodsSupported: Set<String> = emptySet(),
    val metadataUrl: String = "",
)

/** Combined discovery result binding a canonical MCP resource to its validated authorization server. */
data class OAuthDiscoveredEndpoints(
    val canonicalResource: String,
    val protectedResource: ProtectedResourceMetadata,
    val authorizationServer: AuthorizationServerMetadata,
)

/**
 * Pure-KMP metadata discovery client supporting:
 * - RFC 9728 Protected Resource Metadata (`WWW-Authenticate` `resource_metadata` -> path-aware -> root)
 * - RFC 8414 Authorization Server Metadata (path-aware insertion per §3.1) with OIDC Discovery fallback
 * - Strict resource indicator validation, strict issuer validation, HTTPS/loopback enforcement, and PKCE `S256` checks
 */
class OAuthMetadataDiscovery(
    http: HttpTransport,
) {
    private val http = http.forStrictSingleAttempt()

    /**
     * Discovers and validates both Protected Resource Metadata and Authorization Server Metadata
     * for [serverUrl].
     */
    suspend fun discover(
        serverUrl: String,
        challenge: McpAuthChallenge? = null,
        preferredAuthorizationServer: String? = null,
    ): OAuthDiscoveredEndpoints {
        val canonicalResource = requireSecureOAuthUrl(serverUrl, "MCP server URL")
        val prm = discoverProtectedResource(canonicalResource, challenge)
        val selectedAuthServer = selectAuthorizationServer(prm, preferredAuthorizationServer)
        val asMetadata = discoverAuthorizationServer(selectedAuthServer)
        return OAuthDiscoveredEndpoints(
            canonicalResource = canonicalResource,
            protectedResource = prm,
            authorizationServer = asMetadata,
        )
    }

    /**
     * Fetches RFC 9728 Protected Resource Metadata:
     * 1. `challenge.resourceMetadataUrl` (when present)
     * 2. Path-aware `<origin>/.well-known/oauth-protected-resource<path>` (when resource has a path)
     * 3. Root `<origin>/.well-known/oauth-protected-resource`
     */
    suspend fun discoverProtectedResource(
        serverUrl: String,
        challenge: McpAuthChallenge? = null,
    ): ProtectedResourceMetadata {
        val canonicalResource = requireSecureOAuthUrl(serverUrl, "MCP server URL")
        val candidates = buildProtectedResourceCandidates(canonicalResource, challenge)
        var lastError: String? = null
        for (candidateUrl in candidates) {
            when (val fetched = fetchJsonDocument(candidateUrl, "protected resource metadata")) {
                is MetadataFetchResult.Success -> return parseProtectedResourceMetadata(
                    obj = fetched.json,
                    expectedCanonicalResource = canonicalResource,
                    metadataUrl = candidateUrl,
                )
                is MetadataFetchResult.NotFound -> lastError = fetched.detail
            }
        }
        throw McpOAuthException(
            code = OAuthErrorCode.DISCOVERY_FAILED,
            message = "Failed to discover RFC 9728 protected resource metadata for '$canonicalResource': " +
                (lastError ?: "no discovery endpoint succeeded"),
        )
    }

    /**
     * Fetches Authorization Server Metadata using RFC 8414 path-aware insertion with OIDC fallback.
     * Strictly verifies `metadata.issuer == selectedAuthServer` and PKCE `S256` support.
     */
    suspend fun discoverAuthorizationServer(selectedAuthServer: String): AuthorizationServerMetadata {
        val expectedIssuer = selectedAuthServer.trim()
        requireSecureOAuthUrl(expectedIssuer, "Authorization server issuer")
        val candidates = buildAuthorizationServerCandidates(expectedIssuer)
        var lastError: String? = null
        for (candidateUrl in candidates) {
            when (val fetched = fetchJsonDocument(candidateUrl, "authorization server metadata")) {
                is MetadataFetchResult.Success -> return parseAuthorizationServerMetadata(
                    obj = fetched.json,
                    expectedIssuer = expectedIssuer,
                    metadataUrl = candidateUrl,
                )
                is MetadataFetchResult.NotFound -> lastError = fetched.detail
            }
        }
        throw McpOAuthException(
            code = OAuthErrorCode.DISCOVERY_FAILED,
            message = "Failed to discover authorization server metadata for '$expectedIssuer': " +
                (lastError ?: "no discovery endpoint succeeded"),
        )
    }

    private fun buildProtectedResourceCandidates(
        canonicalResource: String,
        challenge: McpAuthChallenge?,
    ): List<String> {
        val parsed = McpResourceUri.parse(canonicalResource)
        val result = linkedSetOf<String>()
        challenge?.resourceMetadataUrl?.trim()?.takeIf(String::isNotEmpty)?.let { headerUrl ->
            result += requireSecureOAuthUrl(headerUrl, "Protected resource metadata URL")
        }
        val cleanPath = parsed.path.takeIf { it.isNotEmpty() && it != "/" }
        if (cleanPath != null) {
            result += "${parsed.origin}$WELL_KNOWN_PROTECTED_RESOURCE$cleanPath"
        }
        result += "${parsed.origin}$WELL_KNOWN_PROTECTED_RESOURCE"
        return result.toList()
    }

    private fun buildAuthorizationServerCandidates(issuerUrl: String): List<String> {
        val parsed = McpResourceUri.parse(issuerUrl)
        val cleanPath = parsed.path.trimEnd('/')
        return if (cleanPath.isNotEmpty()) {
            listOf(
                "${parsed.origin}$WELL_KNOWN_OAUTH_AUTH_SERVER$cleanPath",
                "${parsed.origin}$WELL_KNOWN_OPENID_CONFIG$cleanPath",
                "${parsed.origin}$cleanPath$WELL_KNOWN_OPENID_CONFIG",
            )
        } else {
            listOf(
                "${parsed.origin}$WELL_KNOWN_OAUTH_AUTH_SERVER",
                "${parsed.origin}$WELL_KNOWN_OPENID_CONFIG",
            )
        }
    }

    private suspend fun fetchJsonDocument(url: String, label: String): MetadataFetchResult {
        val response = try {
            http.execute(
                HttpRequest(
                    method = "GET",
                    url = url,
                    headers = mapOf("Accept" to "application/json"),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return MetadataFetchResult.NotFound("transport error at $url: ${error.message ?: error::class.simpleName}")
        }
        if (response.statusCode !in HTTP_OK_MIN..HTTP_OK_MAX) {
            return MetadataFetchResult.NotFound("HTTP ${response.statusCode} at $url")
        }
        val bodyText = response.body.decodeToString()
        val json = parseOAuthJsonObject(bodyText)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.DISCOVERY_FAILED,
                message = "Invalid JSON in $label response from '$url'.",
            )
        return MetadataFetchResult.Success(json)
    }

    private fun parseProtectedResourceMetadata(
        obj: JsonObject,
        expectedCanonicalResource: String,
        metadataUrl: String,
    ): ProtectedResourceMetadata {
        val rawResource = obj.optString("resource")?.trim()?.takeIf(String::isNotEmpty)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.DISCOVERY_FAILED,
                message = "Protected resource metadata at '$metadataUrl' is missing required 'resource' field.",
            )
        val returnedCanonical = try {
            McpResourceUri.canonicalize(rawResource)
        } catch (e: IllegalArgumentException) {
            throw McpOAuthException(
                code = OAuthErrorCode.RESOURCE_MISMATCH,
                message = "Protected resource metadata returned invalid resource URI '$rawResource'.",
                cause = e,
            )
        }
        if (returnedCanonical != expectedCanonicalResource) {
            throw McpOAuthException(
                code = OAuthErrorCode.RESOURCE_MISMATCH,
                message = "Protected resource metadata resource '$returnedCanonical' does not match target '$expectedCanonicalResource'.",
            )
        }
        return ProtectedResourceMetadata(
            resource = returnedCanonical,
            authorizationServers = obj.optStringList("authorization_servers"),
            scopesSupported = obj.optStringSet("scopes_supported"),
            bearerMethodsSupported = obj.optStringList("bearer_methods_supported"),
            resourceName = obj.optString("resource_name"),
            metadataUrl = metadataUrl,
        )
    }

    private fun parseAuthorizationServerMetadata(
        obj: JsonObject,
        expectedIssuer: String,
        metadataUrl: String,
    ): AuthorizationServerMetadata {
        val issuer = obj.optString("issuer")?.trim()?.takeIf(String::isNotEmpty)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.DISCOVERY_FAILED,
                message = "Authorization server metadata at '$metadataUrl' is missing required 'issuer'.",
            )
        if (issuer != expectedIssuer) {
            throw McpOAuthException(
                code = OAuthErrorCode.ISSUER_MISMATCH,
                message = "Authorization server issuer mismatch: expected '$expectedIssuer' but metadata declared '$issuer'.",
            )
        }
        val authEndpoint = requireEndpointField(obj, "authorization_endpoint", metadataUrl)
        val tokenEndpoint = requireEndpointField(obj, "token_endpoint", metadataUrl)
        val registrationEndpoint = optSecureEndpointField(obj, "registration_endpoint")
        val revocationEndpoint = optSecureEndpointField(obj, "revocation_endpoint")
        val pkceMethods = parseAndValidatePkceMethods(obj, issuer)
        return AuthorizationServerMetadata(
            issuer = issuer,
            authorizationEndpoint = authEndpoint,
            tokenEndpoint = tokenEndpoint,
            registrationEndpoint = registrationEndpoint,
            revocationEndpoint = revocationEndpoint,
            scopesSupported = obj.optStringSet("scopes_supported"),
            codeChallengeMethodsSupported = pkceMethods,
            clientIdMetadataDocumentSupported = obj.optBoolean("client_id_metadata_document_supported") == true,
            grantTypesSupported = obj.optStringSet("grant_types_supported"),
            tokenEndpointAuthMethodsSupported = obj.optStringSet("token_endpoint_auth_methods_supported"),
            metadataUrl = metadataUrl,
        )
    }

    private fun selectAuthorizationServer(
        prm: ProtectedResourceMetadata,
        preferred: String?,
    ): String {
        val servers = prm.authorizationServers.map(String::trim).filter(String::isNotEmpty)
        if (servers.isEmpty()) {
            throw McpOAuthException(
                code = OAuthErrorCode.DISCOVERY_FAILED,
                message = "Protected resource metadata for '${prm.resource}' declares no authorization_servers.",
            )
        }
        val trimmedPreferred = preferred?.trim()?.takeIf(String::isNotEmpty)
        if (trimmedPreferred != null && trimmedPreferred in servers) {
            return trimmedPreferred
        }
        return servers.first()
    }

    private fun requireEndpointField(obj: JsonObject, field: String, metadataUrl: String): String {
        val value = obj.optString(field)?.trim()?.takeIf(String::isNotEmpty)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.DISCOVERY_FAILED,
                message = "Authorization server metadata at '$metadataUrl' is missing required '$field'.",
            )
        return requireSecureOAuthUrl(value, "Authorization server $field")
    }

    private fun optSecureEndpointField(obj: JsonObject, field: String): String? {
        val value = obj.optString(field)?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return requireSecureOAuthUrl(value, "Authorization server $field")
    }

    private fun parseAndValidatePkceMethods(obj: JsonObject, issuer: String): Set<String>? {
        val element = obj["code_challenge_methods_supported"]
        if (element == null || element is JsonNull) return null
        val methods = obj.optStringSet("code_challenge_methods_supported")
        if (PkceGenerator.METHOD_S256 !in methods) {
            throw McpOAuthException(
                code = OAuthErrorCode.PKCE_UNSUPPORTED,
                message = "Authorization server '$issuer' does not support required PKCE method '${PkceGenerator.METHOD_S256}'.",
            )
        }
        return methods
    }

    private sealed interface MetadataFetchResult {
        data class Success(val json: JsonObject) : MetadataFetchResult
        data class NotFound(val detail: String) : MetadataFetchResult
    }

    companion object {
        const val WELL_KNOWN_PROTECTED_RESOURCE = "/.well-known/oauth-protected-resource"
        const val WELL_KNOWN_OAUTH_AUTH_SERVER = "/.well-known/oauth-authorization-server"
        const val WELL_KNOWN_OPENID_CONFIG = "/.well-known/openid-configuration"
    }
}

internal fun requireSecureOAuthUrl(url: String, label: String): String = try {
    McpResourceUri.requireSecureUrl(url, label)
} catch (error: IllegalArgumentException) {
    throw McpOAuthException(
        code = OAuthErrorCode.INSECURE_ENDPOINT,
        message = error.message ?: "$label must use HTTPS.",
        cause = error,
    )
}

private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
