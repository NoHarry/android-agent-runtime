package cc.noharry.agent.mcp.auth

import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.agent.transport.redirectSafeHttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Full MCP OAuth 2.1 [McpAuthProvider] implementation in pure KMP Kotlin.
 *
 * Features:
 * - RFC 9728 Protected Resource Metadata discovery + RFC 8414 / OIDC Authorization Server discovery
 * - Strict resource indicator (RFC 8707), issuer, HTTPS/loopback, and PKCE `S256` verification
 * - 3-tier client resolution: pre-configured `clientId` -> Client ID Metadata Document -> RFC 7591 DCR
 * - Single-flight per-binding [Mutex] preventing concurrent refresh storms across coroutines
 * - HTTP `401` refresh + HTTP `403 insufficient_scope` scope-union step-up bounded by `maxStepUpAttempts`
 * - Strict non-interactive rule: never launches interactive auth when `context.interactive == false`,
 *   `config.allowInteractiveAuth == false`, or `launcher == null`; throws [AuthRequiredException] instead
 */
class McpOAuth2Provider(
    private val config: McpOAuthConfig,
    http: HttpTransport = redirectSafeHttpTransport(),
    private val secretStore: SecretStore = InMemorySecretStore(),
    private val launcher: OAuthAuthorizationLauncher? = null,
    private val pkceGenerator: PkceGenerator = PkceGenerator(),
    private val nowMillis: () -> Long = { KitClock.currentTimeMillis() },
) : McpAuthProvider {
    private val discovery = OAuthMetadataDiscovery(http)
    private val registrar = OAuthClientRegistrar(http, secretStore, nowMillis)
    private val tokenClient = OAuthTokenClient(http, nowMillis)

    private val stateGuard = KitReentrantLock()
    private val bindingMutexes = mutableMapOf<String, Mutex>()
    private val discoveryCache = mutableMapOf<DiscoveryCacheKey, OAuthDiscoveredEndpoints>()
    private val authServerCache = mutableMapOf<String, AuthorizationServerMetadata>()
    private val stepUpAttempts = mutableMapOf<String, Int>()

    /** Convenience alias for [authorizationHeader]. */
    suspend fun authorizeRequest(context: McpAuthContext): String? = authorizationHeader(context)

    override suspend fun authorizationHeader(context: McpAuthContext): String? {
        val canonicalResource = McpResourceUri.canonicalize(context.serverUrl)
        val account = effectiveAccount(context)
        val requiredScopes = OAuthCredentialKey.normalizeScopes(context.requiredScopes)
        val cached = loadActiveToken(canonicalResource, account) ?: return null
        if (!cached.grantedScopes.containsAll(requiredScopes)) return null
        if (!cached.isExpiredOrExpiring(nowMillis(), config.tokenRefreshSkewMillis)) {
            return cached.toAuthorizationHeader()
        }
        val bindingId = OAuthCredentialKey.resourceAccountKey(canonicalResource, account)
        return refreshWithSingleFlight(canonicalResource, account, bindingId, requiredScopes)
    }

    override suspend fun onAuthChallenge(
        context: McpAuthContext,
        challenge: McpAuthChallenge,
    ): McpAuthRetryDecision {
        validateChallengeEligibility(challenge)?.let { return it }
        val canonicalResource = try {
            requireSecureOAuthUrl(context.serverUrl, "MCP server URL")
        } catch (error: McpOAuthException) {
            return McpAuthRetryDecision.Fail(error.message ?: "Insecure MCP server URL.", challenge)
        }
        val account = effectiveAccount(context)
        val bindingId = OAuthCredentialKey.resourceAccountKey(canonicalResource, account)
        val tokenBeforeLock = loadActiveToken(canonicalResource, account)
        return lockFor(bindingId).withLock {
            handleChallengeLocked(
                context = context,
                challenge = challenge,
                canonicalResource = canonicalResource,
                account = account,
                bindingId = bindingId,
                tokenBeforeLock = tokenBeforeLock,
            )
        }
    }

    /** Persists [record] bound to its canonical [OAuthCredentialKey] and activates it for `(resource, account)`. */
    suspend fun storeToken(
        record: OAuthTokenRecord,
        account: String = config.account,
    ) {
        val canonicalResource = McpResourceUri.canonicalize(record.resource)
        val normalized = record.copy(
            resource = canonicalResource,
            grantedScopes = OAuthCredentialKey.normalizeScopes(record.grantedScopes),
        )
        val bindingId = OAuthCredentialKey.resourceAccountKey(canonicalResource, account)
        lockFor(bindingId).withLock {
            saveActiveTokenLocked(account, normalized)
        }
    }

    /** Loads the currently active [OAuthTokenRecord] bound to `(serverUrl, account)`, if any. */
    suspend fun loadToken(
        serverUrl: String,
        account: String = config.account,
    ): OAuthTokenRecord? = loadActiveToken(McpResourceUri.canonicalize(serverUrl), account)

    /** Deletes persisted tokens, resets step-up counters, and evicts cached discovery for `(serverUrl, account)`. */
    suspend fun clearCredentials(
        serverUrl: String,
        account: String = config.account,
    ) {
        val canonicalResource = McpResourceUri.canonicalize(serverUrl)
        val bindingId = OAuthCredentialKey.resourceAccountKey(canonicalResource, account)
        lockFor(bindingId).withLock {
            deleteActiveTokenLocked(canonicalResource, account)
            stateGuard.withLock {
                stepUpAttempts.remove(bindingId)
                discoveryCache.keys.removeAll { it.canonicalResource == canonicalResource }
            }
        }
    }

    /** Resets the `403 insufficient_scope` step-up counter for `(serverUrl, account)`. */
    fun resetStepUpAttempts(
        serverUrl: String,
        account: String = config.account,
    ) {
        val bindingId = OAuthCredentialKey.resourceAccountKey(McpResourceUri.canonicalize(serverUrl), account)
        stateGuard.withLock { stepUpAttempts.remove(bindingId) }
    }

    private suspend fun refreshWithSingleFlight(
        canonicalResource: String,
        account: String,
        bindingId: String,
        requiredScopes: Set<String>,
    ): String? = lockFor(bindingId).withLock {
        val current = loadActiveToken(canonicalResource, account) ?: return@withLock null
        if (!current.grantedScopes.containsAll(requiredScopes)) return@withLock null
        if (!current.isExpiredOrExpiring(nowMillis(), config.tokenRefreshSkewMillis)) {
            return@withLock current.toAuthorizationHeader()
        }
        if (current.refreshToken.isNullOrBlank()) {
            return@withLock unexpiredOrNull(current)
        }
        val refreshed = tryProactiveRefreshLocked(canonicalResource, account, current)
        refreshed?.toAuthorizationHeader() ?: unexpiredOrNull(current)
    }

    private suspend fun tryProactiveRefreshLocked(
        canonicalResource: String,
        account: String,
        current: OAuthTokenRecord,
    ): OAuthTokenRecord? = try {
        val asMetadata = resolveAuthServerMetadata(current.issuer)
        val client = resolveRefreshClient(current)
        val refreshed = tokenClient.refreshToken(
            asMetadata = asMetadata,
            client = client,
            currentToken = current,
            canonicalResource = canonicalResource,
        )
        saveActiveTokenLocked(account, refreshed)
        refreshed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: McpOAuthException) {
        if (error.oauthError == OAUTH_ERROR_INVALID_GRANT || current.isExpiredOrExpiring(nowMillis(), 0L)) {
            deleteActiveTokenLocked(canonicalResource, account)
        }
        null
    }

    private suspend fun handleChallengeLocked(
        context: McpAuthContext,
        challenge: McpAuthChallenge,
        canonicalResource: String,
        account: String,
        bindingId: String,
        tokenBeforeLock: OAuthTokenRecord?,
    ): McpAuthRetryDecision {
        val current = loadActiveToken(canonicalResource, account)
        val requestedMinimum = OAuthCredentialKey.normalizeScopes(context.requiredScopes + challenge.requiredScopes)
        reusableConcurrentToken(current, tokenBeforeLock, requestedMinimum)?.let { reused ->
            return McpAuthRetryDecision.Retry(reused.toAuthorizationHeader())
        }
        if (challenge.isInsufficientScope && currentStepUpCount(bindingId) >= config.maxStepUpAttempts) {
            return McpAuthRetryDecision.Fail(
                message = "Exceeded maximum scope step-up attempts (${config.maxStepUpAttempts}).",
                challenge = challenge,
            )
        }
        val endpoints = try {
            resolveEndpoints(canonicalResource, challenge)
        } catch (error: McpOAuthException) {
            return McpAuthRetryDecision.Fail(error.message ?: "OAuth metadata discovery failed.", challenge)
        }
        val client = try {
            registrar.resolveClient(config, endpoints.authorizationServer)
        } catch (error: McpOAuthException) {
            return McpAuthRetryDecision.Fail(error.message ?: "OAuth client registration failed.", challenge)
        }
        val targetScopes = computeTargetScopes(current, context, challenge, endpoints.protectedResource)
        attemptChallengeRefresh(
            current = current,
            asMetadata = endpoints.authorizationServer,
            client = client,
            canonicalResource = canonicalResource,
            account = account,
            targetScopes = targetScopes,
            challenge = challenge,
            bindingId = bindingId,
        )?.let { return McpAuthRetryDecision.Retry(it.toAuthorizationHeader()) }
        return performInteractiveOrRequireAuth(
            context = context,
            challenge = challenge,
            endpoints = endpoints,
            client = client,
            targetScopes = targetScopes,
            account = account,
            bindingId = bindingId,
        )
    }

    private suspend fun attemptChallengeRefresh(
        current: OAuthTokenRecord?,
        asMetadata: AuthorizationServerMetadata,
        client: OAuthClientCredentials,
        canonicalResource: String,
        account: String,
        targetScopes: Set<String>,
        challenge: McpAuthChallenge,
        bindingId: String,
    ): OAuthTokenRecord? {
        if (current == null || current.refreshToken.isNullOrBlank()) return null
        val sameBinding = current.issuer == asMetadata.issuer &&
            current.resource == canonicalResource &&
            current.clientId == client.clientId
        if (!sameBinding || !current.grantedScopes.containsAll(targetScopes)) return null
        return try {
            val refreshed = tokenClient.refreshToken(asMetadata, client, current, canonicalResource, targetScopes)
            if (challenge.isInsufficientScope) incrementStepUp(bindingId)
            saveActiveTokenLocked(account, refreshed)
            refreshed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: McpOAuthException) {
            deleteActiveTokenLocked(canonicalResource, account)
            null
        }
    }

    private suspend fun performInteractiveOrRequireAuth(
        context: McpAuthContext,
        challenge: McpAuthChallenge,
        endpoints: OAuthDiscoveredEndpoints,
        client: OAuthClientCredentials,
        targetScopes: Set<String>,
        account: String,
        bindingId: String,
    ): McpAuthRetryDecision {
        val pkce = pkceGenerator.generate()
        val state = pkceGenerator.generateState()
        val authRequest = tokenClient.buildAuthorizationRequest(
            asMetadata = endpoints.authorizationServer,
            client = client,
            canonicalResource = endpoints.canonicalResource,
            redirectUri = config.redirectUri,
            pkce = pkce,
            state = state,
            scopes = targetScopes,
        )
        val activeLauncher = launcher
        if (!context.interactive || !config.allowInteractiveAuth || activeLauncher == null) {
            throw AuthRequiredException(
                challenge = challenge,
                message = buildAuthRequiredMessage(challenge, targetScopes),
                authorizationUrl = authRequest.authorizationUrl,
                requiredScopes = targetScopes,
            )
        }
        if (challenge.isInsufficientScope) incrementStepUp(bindingId)
        val launchOutcome = invokeAuthorizationLauncher(activeLauncher, authRequest, pkce, client, challenge)
        val callback = launchOutcome.first ?: return launchOutcome.second!!
        return completeAuthorizationCallback(callback, state, pkce, endpoints, client, targetScopes, account, challenge)
    }

    private suspend fun invokeAuthorizationLauncher(
        activeLauncher: OAuthAuthorizationLauncher,
        authRequest: OAuthAuthorizationRequest,
        pkce: PkcePair,
        client: OAuthClientCredentials,
        challenge: McpAuthChallenge,
    ): Pair<OAuthAuthorizationCallback?, McpAuthRetryDecision?> = try {
        activeLauncher.authorize(authRequest) to null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (auth: AuthRequiredException) {
        throw auth
    } catch (error: Exception) {
        val safe = OAuthSecretRedactor.redact(
            error.message ?: error::class.simpleName ?: "Authorization launcher failed",
            listOf(pkce.codeVerifier, client.clientSecret),
        )
        null to McpAuthRetryDecision.Fail("Interactive authorization failed: $safe", challenge)
    }

    private suspend fun completeAuthorizationCallback(
        callback: OAuthAuthorizationCallback,
        expectedState: String,
        pkce: PkcePair,
        endpoints: OAuthDiscoveredEndpoints,
        client: OAuthClientCredentials,
        targetScopes: Set<String>,
        account: String,
        challenge: McpAuthChallenge,
    ): McpAuthRetryDecision {
        val secrets = listOf(pkce.codeVerifier, client.clientSecret, callback.code)
        if (!callback.error.isNullOrBlank()) {
            val detail = OAuthSecretRedactor.redact(
                listOfNotNull(callback.error, callback.errorDescription).joinToString(": "),
                secrets,
            )
            return McpAuthRetryDecision.Fail("OAuth authorization failed ($detail).", challenge)
        }
        if (callback.state == null || !constantTimeEquals(callback.state, expectedState)) {
            return McpAuthRetryDecision.Fail("OAuth authorization callback state mismatch.", challenge)
        }
        val code = callback.code?.takeIf(String::isNotBlank)
            ?: return McpAuthRetryDecision.Fail("OAuth authorization callback missing authorization code.", challenge)
        return try {
            val token = tokenClient.exchangeAuthorizationCode(
                asMetadata = endpoints.authorizationServer,
                client = client,
                canonicalResource = endpoints.canonicalResource,
                redirectUri = config.redirectUri,
                code = code,
                codeVerifier = pkce.codeVerifier,
                requestedScopes = targetScopes,
            )
            saveActiveTokenLocked(account, token)
            McpAuthRetryDecision.Retry(token.toAuthorizationHeader())
        } catch (error: McpOAuthException) {
            val safeMessage = OAuthSecretRedactor.redact(error.message ?: "OAuth token exchange failed.", secrets)
            McpAuthRetryDecision.Fail(safeMessage, challenge)
        }
    }

    private suspend fun resolveEndpoints(
        canonicalResource: String,
        challenge: McpAuthChallenge,
    ): OAuthDiscoveredEndpoints {
        val cacheKey = DiscoveryCacheKey(canonicalResource, challenge.resourceMetadataUrl?.trim())
        stateGuard.withLock { discoveryCache[cacheKey] }?.let { return it }
        val discovered = discovery.discover(
            serverUrl = canonicalResource,
            challenge = challenge,
            preferredAuthorizationServer = config.preferredAuthorizationServer,
        )
        stateGuard.withLock {
            discoveryCache[cacheKey] = discovered
            authServerCache[discovered.authorizationServer.issuer] = discovered.authorizationServer
        }
        return discovered
    }

    private suspend fun resolveAuthServerMetadata(issuer: String): AuthorizationServerMetadata {
        stateGuard.withLock { authServerCache[issuer] }?.let { return it }
        val discovered = discovery.discoverAuthorizationServer(issuer)
        stateGuard.withLock { authServerCache[discovered.issuer] = discovered }
        return discovered
    }

    private suspend fun resolveRefreshClient(current: OAuthTokenRecord): OAuthClientCredentials {
        if (config.clientId?.trim() == current.clientId) {
            return OAuthClientCredentials(
                clientId = current.clientId,
                clientSecret = config.clientSecret,
                tokenEndpointAuthMethod = if (config.clientSecret != null) {
                    OAuthClientRegistrar.AUTH_METHOD_POST
                } else {
                    OAuthClientRegistrar.AUTH_METHOD_NONE
                },
                source = OAuthClientSource.PRECONFIGURED,
            )
        }
        val persisted = registrar.loadPersistedRegistration(current.issuer, config.redirectUri)
        if (persisted != null && persisted.clientId == current.clientId) {
            return persisted
        }
        return OAuthClientCredentials(
            clientId = current.clientId,
            clientSecret = null,
            tokenEndpointAuthMethod = OAuthClientRegistrar.AUTH_METHOD_NONE,
        )
    }

    private fun computeTargetScopes(
        current: OAuthTokenRecord?,
        context: McpAuthContext,
        challenge: McpAuthChallenge,
        prm: ProtectedResourceMetadata,
    ): Set<String> {
        val combined = OAuthCredentialKey.normalizeScopes(
            current?.grantedScopes.orEmpty() +
                config.defaultScopes +
                context.requiredScopes +
                challenge.requiredScopes,
        )
        if (combined.isNotEmpty() || current != null) return combined
        return OAuthCredentialKey.normalizeScopes(prm.scopesSupported)
    }

    private fun validateChallengeEligibility(challenge: McpAuthChallenge): McpAuthRetryDecision.Fail? {
        if (challenge.statusCode == McpAuthChallenge.HTTP_FORBIDDEN && !challenge.isInsufficientScope) {
            return McpAuthRetryDecision.Fail(
                message = challenge.errorDescription ?: "Access denied (HTTP 403).",
                challenge = challenge,
            )
        }
        if (challenge.statusCode != McpAuthChallenge.HTTP_UNAUTHORIZED && !challenge.isInsufficientScope) {
            return McpAuthRetryDecision.Fail(
                message = "Unsupported authentication challenge status HTTP ${challenge.statusCode}.",
                challenge = challenge,
            )
        }
        val scheme = challenge.scheme
        if (scheme != null && !scheme.equals(McpAuthChallenge.SCHEME_BEARER, ignoreCase = true)) {
            return McpAuthRetryDecision.Fail(
                message = "Unsupported authentication scheme '$scheme'.",
                challenge = challenge,
            )
        }
        return null
    }

    private fun reusableConcurrentToken(
        current: OAuthTokenRecord?,
        tokenBeforeLock: OAuthTokenRecord?,
        requiredScopes: Set<String>,
    ): OAuthTokenRecord? {
        if (current == null) return null
        if (current.accessToken == tokenBeforeLock?.accessToken) return null
        if (current.isExpiredOrExpiring(nowMillis(), config.tokenRefreshSkewMillis)) return null
        if (!current.grantedScopes.containsAll(requiredScopes)) return null
        return current
    }

    private suspend fun loadActiveToken(canonicalResource: String, account: String): OAuthTokenRecord? {
        val pointerRaw = secretStore.get(OAuthCredentialKey.resourceAccountKey(canonicalResource, account)) ?: return null
        val pointer = parseOAuthJsonObject(pointerRaw) ?: return null
        val storageKey = pointer.optString(FIELD_ACTIVE_STORAGE_KEY) ?: return null
        val recordRaw = secretStore.get(storageKey) ?: return null
        val record = OAuthTokenRecord.fromStorageJson(recordRaw) ?: return null
        val recordResource = try {
            McpResourceUri.canonicalize(record.resource)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return record.takeIf { recordResource == canonicalResource }
    }

    private suspend fun saveActiveTokenLocked(account: String, record: OAuthTokenRecord) {
        val credentialKey = record.credentialKey(account)
        val newStorageKey = credentialKey.storageKey()
        val bindingKey = credentialKey.resourceAccountBindingKey()
        val oldStorageKey = secretStore.get(bindingKey)
            ?.let(::parseOAuthJsonObject)
            ?.optString(FIELD_ACTIVE_STORAGE_KEY)
        if (oldStorageKey != null && oldStorageKey != newStorageKey) {
            secretStore.delete(oldStorageKey)
        }
        secretStore.put(newStorageKey, record.toStorageJson())
        val pointerJson = buildJsonObject {
            put(FIELD_ACTIVE_STORAGE_KEY, newStorageKey)
            put("issuer", record.issuer)
            put("resource", record.resource)
            put("clientId", record.clientId)
            put("account", account)
        }.toString()
        secretStore.put(bindingKey, pointerJson)
    }

    private suspend fun deleteActiveTokenLocked(canonicalResource: String, account: String) {
        val bindingKey = OAuthCredentialKey.resourceAccountKey(canonicalResource, account)
        val oldStorageKey = secretStore.get(bindingKey)
            ?.let(::parseOAuthJsonObject)
            ?.optString(FIELD_ACTIVE_STORAGE_KEY)
        if (oldStorageKey != null) {
            secretStore.delete(oldStorageKey)
        }
        secretStore.delete(bindingKey)
    }

    private fun unexpiredOrNull(record: OAuthTokenRecord): String? =
        if (record.isExpiredOrExpiring(nowMillis(), 0L)) null else record.toAuthorizationHeader()

    private fun effectiveAccount(context: McpAuthContext): String =
        context.account?.trim()?.takeIf(String::isNotEmpty) ?: config.account

    private fun lockFor(bindingId: String): Mutex = stateGuard.withLock {
        bindingMutexes.getOrPut(bindingId) { Mutex() }
    }

    private fun currentStepUpCount(bindingId: String): Int =
        stateGuard.withLock { stepUpAttempts[bindingId] ?: 0 }

    private fun incrementStepUp(bindingId: String) {
        stateGuard.withLock { stepUpAttempts[bindingId] = (stepUpAttempts[bindingId] ?: 0) + 1 }
    }

    private fun buildAuthRequiredMessage(challenge: McpAuthChallenge, scopes: Set<String>): String {
        val base = challenge.errorDescription?.takeIf(String::isNotBlank)
            ?: if (challenge.isInsufficientScope) {
                "Additional OAuth scopes required (${scopes.sorted().joinToString(" ")})."
            } else {
                "Interactive OAuth authentication required (HTTP ${challenge.statusCode})."
            }
        return OAuthSecretRedactor.redact(base)
    }

    private data class DiscoveryCacheKey(
        val canonicalResource: String,
        val resourceMetadataUrl: String?,
    )

    private companion object {
        const val FIELD_ACTIVE_STORAGE_KEY = "activeStorageKey"
        const val OAUTH_ERROR_INVALID_GRANT = "invalid_grant"
    }
}
