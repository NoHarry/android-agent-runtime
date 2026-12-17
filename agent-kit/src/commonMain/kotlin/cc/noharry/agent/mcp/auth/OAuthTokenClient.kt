package cc.noharry.agent.mcp.auth

import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.forStrictSingleAttempt
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure-KMP OAuth 2.1 authorization URL builder and token endpoint client.
 *
 * Always includes RFC 8707 `resource=<canonicalResource>` on authorization URLs, authorization code
 * exchanges, and refresh token requests, and redacts all secrets from thrown exceptions.
 */
class OAuthTokenClient(
    http: HttpTransport,
    private val nowMillis: () -> Long = { KitClock.currentTimeMillis() },
) {
    private val http = http.forStrictSingleAttempt()

    /** Builds an OAuth 2.1 + PKCE `S256` + RFC 8707 authorization request. */
    fun buildAuthorizationRequest(
        asMetadata: AuthorizationServerMetadata,
        client: OAuthClientCredentials,
        canonicalResource: String,
        redirectUri: String,
        pkce: PkcePair,
        state: String,
        scopes: Set<String>,
    ): OAuthAuthorizationRequest {
        val secureAuthEndpoint = requireSecureOAuthUrl(asMetadata.authorizationEndpoint, "Authorization endpoint")
        val normalizedResource = McpResourceUri.canonicalize(canonicalResource)
        val normalizedScopes = OAuthCredentialKey.normalizeScopes(scopes)
        val params = buildList {
            add("response_type" to "code")
            add("client_id" to client.clientId)
            add("redirect_uri" to redirectUri)
            add("code_challenge" to pkce.codeChallenge)
            add("code_challenge_method" to pkce.codeChallengeMethod)
            add("state" to state)
            add("resource" to normalizedResource)
            if (normalizedScopes.isNotEmpty()) {
                add("scope" to normalizedScopes.sorted().joinToString(" "))
            }
        }
        return OAuthAuthorizationRequest(
            authorizationUrl = appendQueryParameters(secureAuthEndpoint, params),
            redirectUri = redirectUri,
            state = state,
            issuer = asMetadata.issuer,
            resource = normalizedResource,
            clientId = client.clientId,
            scopes = normalizedScopes,
        )
    }

    /** Exchanges an authorization [code] + PKCE [codeVerifier] for an [OAuthTokenRecord]. */
    suspend fun exchangeAuthorizationCode(
        asMetadata: AuthorizationServerMetadata,
        client: OAuthClientCredentials,
        canonicalResource: String,
        redirectUri: String,
        code: String,
        codeVerifier: String,
        requestedScopes: Set<String>,
    ): OAuthTokenRecord {
        val tokenEndpoint = requireSecureOAuthUrl(asMetadata.tokenEndpoint, "Token endpoint")
        val normalizedResource = McpResourceUri.canonicalize(canonicalResource)
        val params = mutableListOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "client_id" to client.clientId,
            "code_verifier" to codeVerifier,
            "resource" to normalizedResource,
        )
        val headers = buildTokenRequestHeaders(client, params)
        val secrets = listOf(code, codeVerifier, client.clientSecret)
        val response = executeTokenPost(
            tokenEndpoint = tokenEndpoint,
            headers = headers,
            params = params,
            errorCode = OAuthErrorCode.TOKEN_EXCHANGE_FAILED,
            secrets = secrets,
        )
        return parseTokenResponse(
            response = response,
            issuer = asMetadata.issuer,
            canonicalResource = normalizedResource,
            clientId = client.clientId,
            fallbackRefreshToken = null,
            fallbackScopes = OAuthCredentialKey.normalizeScopes(requestedScopes),
            errorCode = OAuthErrorCode.TOKEN_EXCHANGE_FAILED,
            secrets = secrets,
        )
    }

    /** Refreshes an existing [OAuthTokenRecord] while binding RFC 8707 `resource=<canonicalResource>`. */
    suspend fun refreshToken(
        asMetadata: AuthorizationServerMetadata,
        client: OAuthClientCredentials,
        currentToken: OAuthTokenRecord,
        canonicalResource: String,
        requestedScopes: Set<String> = emptySet(),
    ): OAuthTokenRecord {
        val refreshToken = currentToken.refreshToken?.takeIf(String::isNotBlank)
            ?: throw McpOAuthException(
                code = OAuthErrorCode.TOKEN_REFRESH_FAILED,
                message = "Cannot refresh token without a refresh token.",
            )
        val tokenEndpoint = requireSecureOAuthUrl(asMetadata.tokenEndpoint, "Token endpoint")
        val normalizedResource = McpResourceUri.canonicalize(canonicalResource)
        val normalizedScopes = OAuthCredentialKey.normalizeScopes(requestedScopes)
        val params = mutableListOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to client.clientId,
            "resource" to normalizedResource,
        )
        if (normalizedScopes.isNotEmpty()) {
            params += "scope" to normalizedScopes.sorted().joinToString(" ")
        }
        val headers = buildTokenRequestHeaders(client, params)
        val secrets = listOf(currentToken.accessToken, refreshToken, client.clientSecret)
        val response = executeTokenPost(
            tokenEndpoint = tokenEndpoint,
            headers = headers,
            params = params,
            errorCode = OAuthErrorCode.TOKEN_REFRESH_FAILED,
            secrets = secrets,
        )
        return parseTokenResponse(
            response = response,
            issuer = asMetadata.issuer,
            canonicalResource = normalizedResource,
            clientId = client.clientId,
            fallbackRefreshToken = refreshToken,
            fallbackScopes = normalizedScopes.ifEmpty { currentToken.grantedScopes },
            errorCode = OAuthErrorCode.TOKEN_REFRESH_FAILED,
            secrets = secrets,
        )
    }

    private fun buildTokenRequestHeaders(
        client: OAuthClientCredentials,
        params: MutableList<Pair<String, String>>,
    ): Map<String, String> = buildMap {
        put("Content-Type", "application/x-www-form-urlencoded")
        put("Accept", "application/json")
        val secret = client.clientSecret
        if (!secret.isNullOrEmpty()) {
            if (client.tokenEndpointAuthMethod == OAuthClientRegistrar.AUTH_METHOD_BASIC) {
                val encoded = Base64.encode("${percentEncode(client.clientId)}:${percentEncode(secret)}".encodeToByteArray())
                put("Authorization", "Basic $encoded")
            } else {
                params += "client_secret" to secret
            }
        }
    }

    private suspend fun executeTokenPost(
        tokenEndpoint: String,
        headers: Map<String, String>,
        params: List<Pair<String, String>>,
        errorCode: OAuthErrorCode,
        secrets: List<String?>,
    ): HttpResponse = try {
        http.execute(
            HttpRequest(
                method = "POST",
                url = tokenEndpoint,
                headers = headers,
                body = encodeFormBody(params).encodeToByteArray(),
            ),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val sanitized = OAuthSecretRedactor.redact(error.message ?: error::class.simpleName ?: "error", secrets)
        throw McpOAuthException(
            code = errorCode,
            message = "OAuth token request failed: $sanitized",
            cause = error,
        )
    }

    private fun parseTokenResponse(
        response: HttpResponse,
        issuer: String,
        canonicalResource: String,
        clientId: String,
        fallbackRefreshToken: String?,
        fallbackScopes: Set<String>,
        errorCode: OAuthErrorCode,
        secrets: List<String?>,
    ): OAuthTokenRecord {
        val obj = parseOAuthJsonObject(response.body.decodeToString())
        if (response.statusCode !in HTTP_OK_MIN..HTTP_OK_MAX) {
            throwHttpTokenError(response.statusCode, obj, errorCode, secrets)
        }
        val accessToken = obj?.optString("access_token")?.takeIf(String::isNotBlank)
            ?: throw McpOAuthException(errorCode, "OAuth token response is missing required 'access_token'.")
        val refreshToken = obj.optString("refresh_token")?.takeIf(String::isNotBlank) ?: fallbackRefreshToken
        val tokenType = obj.optString("token_type")?.takeIf(String::isNotBlank) ?: McpAuthChallenge.SCHEME_BEARER
        val expiresAt = obj["expires_in"]?.jsonPrimitive?.longOrNull?.let { nowMillis() + it * MILLIS_PER_SECOND }
        val responseScopeRaw = obj.optString("scope")
        val grantedScopes = OAuthCredentialKey.normalizeScopes(
            responseScopeRaw?.let(::parseSpaceDelimitedScopes) ?: fallbackScopes,
        )
        return OAuthTokenRecord(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtEpochMillis = expiresAt,
            tokenType = tokenType,
            grantedScopes = grantedScopes,
            issuer = issuer,
            resource = canonicalResource,
            clientId = clientId,
        )
    }

    private fun throwHttpTokenError(
        statusCode: Int,
        obj: kotlinx.serialization.json.JsonObject?,
        errorCode: OAuthErrorCode,
        secrets: List<String?>,
    ): Nothing {
        val err = obj?.optString("error")
        val desc = obj?.optString("error_description")
        val detail = OAuthSecretRedactor.redact(
            listOfNotNull(err, desc).joinToString(": ").ifEmpty { "HTTP $statusCode" },
            secrets,
        )
        throw McpOAuthException(
            code = errorCode,
            message = "OAuth token endpoint rejected request ($detail).",
            oauthError = err,
        )
    }
}

private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val MILLIS_PER_SECOND = 1000L
