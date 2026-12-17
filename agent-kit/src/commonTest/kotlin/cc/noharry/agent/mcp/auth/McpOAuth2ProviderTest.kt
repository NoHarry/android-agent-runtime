package cc.noharry.agent.mcp.auth

import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.mcp.McpToolCatalogStore
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.mcp.StreamableMcpClient
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import kotlinx.coroutines.yield
import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

class McpOAuth2ProviderTest {
    private val serverUrl = "https://MCP.Example.COM:443/v1/mcp#frag"
    private val canonicalResource = "https://mcp.example.com/v1/mcp"
    private val issuer = "https://auth.example.com"

    @Test
    fun interactiveAuthFlowVerifiesPkceStateAndIncludesRfc8707ResourceOnAuthAndToken() = runTest {
        val clock = MutableTestClock()
        val transport = createStandardOAuthTransport()
        var capturedAuthRequest: OAuthAuthorizationRequest? = null
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            launcher = { req ->
                capturedAuthRequest = req
                OAuthAuthorizationCallback(code = "auth-code-123", state = req.state)
            },
            nowMillis = clock.asProvider(),
        )
        val challenge = McpAuthChallenge.parse(401, """Bearer realm="mcp", scope="tools:read"""")
        val decision = provider.onAuthChallenge(McpAuthContext(serverUrl = serverUrl), challenge)
        val retry = assertIs<McpAuthRetryDecision.Retry>(decision)
        assertEquals("Bearer access-from-code", retry.authorizationHeader)

        val authReq = assertNotNull(capturedAuthRequest)
        val authParams = parseQueryParameters(authReq.authorizationUrl)
        assertEquals(canonicalResource, authParams["resource"])
        assertEquals("S256", authParams["code_challenge_method"])
        assertEquals("tools:read", authParams["scope"])

        val tokenReq = transport.requestsFor("/token").single()
        val tokenParams = tokenReq.formParams()
        assertEquals(canonicalResource, tokenParams["resource"])
        assertEquals("authorization_code", tokenParams["grant_type"])
        val verifier = assertNotNull(tokenParams["code_verifier"])
        assertEquals(authParams["code_challenge"], PkceGenerator.deriveS256Challenge(verifier))
    }

    @Test
    fun stateMismatchAbortsBeforeTokenExchange() = runTest {
        val transport = createStandardOAuthTransport()
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            launcher = { OAuthAuthorizationCallback(code = "code-1", state = "tampered-state") },
        )
        val decision = provider.onAuthChallenge(
            McpAuthContext(serverUrl = serverUrl),
            McpAuthChallenge.parse(401, """Bearer realm="mcp""""),
        )
        val fail = assertIs<McpAuthRetryDecision.Fail>(decision)
        assertTrue("state mismatch" in fail.message.lowercase())
        assertTrue(transport.requestsFor("/token").isEmpty())
    }

    @Test
    fun unauthorized401RefreshesExistingTokenWithRfc8707ResourceWithoutCallingLauncher() = runTest {
        val clock = MutableTestClock()
        var launcherCalls = 0
        val transport = createStandardOAuthTransport()
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            launcher = {
                launcherCalls++
                OAuthAuthorizationCallback(code = "unused", state = it.state)
            },
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord(
                accessToken = "stale-access",
                refreshToken = "refresh-1",
                expiresAtEpochMillis = clock.now - 1000L,
                grantedScopes = setOf("tools:read"),
                issuer = issuer,
                resource = canonicalResource,
                clientId = "client-1",
            ),
        )
        val decision = provider.onAuthChallenge(
            McpAuthContext(serverUrl = serverUrl),
            McpAuthChallenge.parse(401, """Bearer error="invalid_token""""),
        )
        val retry = assertIs<McpAuthRetryDecision.Retry>(decision)
        assertEquals("Bearer refreshed-access-1", retry.authorizationHeader)
        assertEquals(0, launcherCalls)

        val refreshReq = transport.requestsFor("/token").single().formParams()
        assertEquals("refresh_token", refreshReq["grant_type"])
        assertEquals("refresh-1", refreshReq["refresh_token"])
        assertEquals(canonicalResource, refreshReq["resource"])
        assertEquals("refresh-rotated-1", provider.loadToken(serverUrl)?.refreshToken)
    }

    @Test
    fun forbidden403InsufficientScopeUnionsScopesAndEnforcesMaxStepUpAttempts() = runTest {
        val clock = MutableTestClock()
        val observedScopes = mutableListOf<Set<String>>()
        val transport = createStandardOAuthTransport()
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1", maxStepUpAttempts = 2),
            http = transport,
            launcher = { req ->
                observedScopes += req.scopes
                OAuthAuthorizationCallback(code = "step-up-${observedScopes.size}", state = req.state)
            },
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord(
                accessToken = "read-only-token",
                refreshToken = "refresh-read",
                expiresAtEpochMillis = clock.now + 3_600_000L,
                grantedScopes = setOf("tools:read"),
                issuer = issuer,
                resource = canonicalResource,
                clientId = "client-1",
            ),
        )
        val stepUpChallenge = McpAuthChallenge.parse(
            403,
            """Bearer error="insufficient_scope", scope="tools:write"""",
        )
        assertIs<McpAuthRetryDecision.Retry>(provider.onAuthChallenge(McpAuthContext(serverUrl), stepUpChallenge))
        assertEquals(setOf("tools:read", "tools:write"), observedScopes.single())

        val adminChallenge = McpAuthChallenge.parse(
            403,
            """Bearer error="insufficient_scope", scope="tools:admin"""",
        )
        assertIs<McpAuthRetryDecision.Retry>(provider.onAuthChallenge(McpAuthContext(serverUrl), adminChallenge))
        assertEquals(setOf("tools:read", "tools:write", "tools:admin"), observedScopes[1])

        // Third step-up exceeds maxStepUpAttempts (2) and aborts without invoking launcher.
        val exceeded = provider.onAuthChallenge(McpAuthContext(serverUrl), adminChallenge)
        assertIs<McpAuthRetryDecision.Fail>(exceeded)
        assertEquals(2, observedScopes.size)

        // Generic 403 without insufficient_scope fails immediately.
        val generic403 = provider.onAuthChallenge(McpAuthContext(serverUrl), McpAuthChallenge(statusCode = 403))
        assertIs<McpAuthRetryDecision.Fail>(generic403)
    }

    @Test
    fun concurrentExpiringTokenRequestsPerformSingleFlightRefresh() = runTest {
        val clock = MutableTestClock()
        var refreshCount = 0
        val transport = createStandardOAuthTransport(
            onToken = { params ->
                if (params["grant_type"] == "refresh_token") {
                    refreshCount++
                    delay(50)
                    jsonHttpResponse("""{"access_token":"single-flight-token-$refreshCount","refresh_token":"rt-next","expires_in":3600}""")
                } else {
                    statusHttpResponse(400)
                }
            },
        )
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(
                redirectUri = "http://127.0.0.1/cb",
                clientId = "client-1",
                tokenRefreshSkewMillis = 60_000L,
            ),
            http = transport,
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord(
                accessToken = "soon-expiring",
                refreshToken = "rt-initial",
                expiresAtEpochMillis = clock.now + 10_000L,
                grantedScopes = setOf("tools:read"),
                issuer = issuer,
                resource = canonicalResource,
                clientId = "client-1",
            ),
        )
        val results = (1..12).map {
            async { provider.authorizeRequest(McpAuthContext(serverUrl = serverUrl)) }
        }.awaitAll()

        assertEquals(1, refreshCount)
        assertTrue(results.all { it == "Bearer single-flight-token-1" })
    }

    @Test
    fun concurrentUnauthorizedChallengesDeduplicateSingleFlightRefresh() = runTest {
        val clock = MutableTestClock()
        var refreshCount = 0
        val transport = createStandardOAuthTransport(
            onToken = { params ->
                if (params["grant_type"] == "refresh_token") {
                    refreshCount++
                    delay(50)
                    jsonHttpResponse("""{"access_token":"dedup-token-$refreshCount","refresh_token":"rt-2","expires_in":3600}""")
                } else {
                    statusHttpResponse(400)
                }
            },
        )
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord("revoked-token", "rt-1", clock.now + 3_600_000L, "Bearer", setOf("read"), issuer, canonicalResource, "client-1"),
        )
        val challenge = McpAuthChallenge.parse(401, """Bearer error="invalid_token"""")
        val decisions = (1..8).map {
            async { provider.onAuthChallenge(McpAuthContext(serverUrl), challenge) }
        }.awaitAll()

        assertEquals(1, refreshCount)
        assertTrue(decisions.all { it is McpAuthRetryDecision.Retry && it.authorizationHeader == "Bearer dedup-token-1" })
    }

    @Test
    fun revokedRefreshTokenFallsBackToInteractiveOrAuthRequiredAndIssuerMismatchAborts() = runTest {
        val clock = MutableTestClock()
        val revokedTransport = createStandardOAuthTransport(
            onToken = { params ->
                if (params["grant_type"] == "refresh_token") {
                    jsonHttpResponse("""{"error":"invalid_grant","error_description":"revoked"}""", statusCode = 400)
                } else {
                    defaultTokenResponse(params)
                }
            },
        )
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = revokedTransport,
            launcher = { OAuthAuthorizationCallback(code = "fresh-code", state = it.state) },
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord("old", "revoked-rt", clock.now - 1000L, "Bearer", setOf("tools:read"), issuer, canonicalResource, "client-1"),
        )
        val challenge = McpAuthChallenge.parse(401, """Bearer error="invalid_token"""")
        val retried = assertIs<McpAuthRetryDecision.Retry>(provider.onAuthChallenge(McpAuthContext(serverUrl), challenge))
        assertEquals("Bearer access-from-code", retried.authorizationHeader)

        var launcherCalls = 0
        val badIssuerTransport = FakeOAuthHttpTransport { req ->
            when {
                "oauth-protected-resource" in req.url -> jsonHttpResponse(prmJson(canonicalResource, listOf(issuer)))
                "oauth-authorization-server" in req.url -> jsonHttpResponse(asMetadataJson(issuer = "https://evil.example.com"))
                else -> statusHttpResponse(404)
            }
        }
        val badIssuerProvider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = badIssuerTransport,
            launcher = { launcherCalls++; OAuthAuthorizationCallback("x", it.state) },
        )
        val fail = assertIs<McpAuthRetryDecision.Fail>(
            badIssuerProvider.onAuthChallenge(McpAuthContext(serverUrl), challenge),
        )
        assertTrue("issuer mismatch" in fail.message.lowercase())
        assertEquals(0, launcherCalls)
    }

    @Test
    fun nonInteractiveStepUpThrowsAuthRequiredWithUnionScopesWithoutCallingLauncher() = runTest {
        val clock = MutableTestClock()
        var launcherCalls = 0
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = createStandardOAuthTransport(),
            launcher = { launcherCalls++; OAuthAuthorizationCallback("never", it.state) },
            nowMillis = clock.asProvider(),
        )
        provider.storeToken(
            OAuthTokenRecord("read-tok", "rt-read", clock.now + 3_600_000L, "Bearer", setOf("tools:read"), issuer, canonicalResource, "client-1"),
        )
        val challenge = McpAuthChallenge.parse(403, """Bearer error="insufficient_scope", scope="tools:write"""")
        val thrown = assertFailsWith<AuthRequiredException> {
            provider.onAuthChallenge(McpAuthContext(serverUrl = serverUrl, interactive = false), challenge)
        }
        assertEquals(0, launcherCalls)
        assertEquals(setOf("tools:read", "tools:write"), thrown.requiredScopes)
        assertEquals(challenge, thrown.challenge)
        assertEquals("tools:read tools:write", parseQueryParameters(assertNotNull(thrown.authorizationUrl))["scope"])
    }

    @Test
    fun nonInteractiveBackgroundThrowsAuthRequiredExceptionWithoutCallingLauncher() = runTest {
        var launcherCalls = 0
        val transport = createStandardOAuthTransport()
        val launcher = OAuthAuthorizationLauncher { req ->
            launcherCalls++
            OAuthAuthorizationCallback(code = "never-called", state = req.state)
        }
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            launcher = launcher,
        )
        val challenge = McpAuthChallenge.parse(401, """Bearer realm="mcp", scope="tools:read"""")
        val thrown = assertFailsWith<AuthRequiredException> {
            provider.onAuthChallenge(McpAuthContext(serverUrl = serverUrl, interactive = false), challenge)
        }
        assertEquals(0, launcherCalls)
        assertEquals(challenge, thrown.challenge)
        assertEquals(setOf("tools:read"), thrown.requiredScopes)
        val authUrl = assertNotNull(thrown.authorizationUrl)
        assertEquals(canonicalResource, parseQueryParameters(authUrl)["resource"])

        // Also throws when no launcher is provided even with interactive = true.
        val noLauncherProvider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = transport,
            launcher = null,
        )
        val noLauncherError = assertFailsWith<AuthRequiredException> {
            noLauncherProvider.onAuthChallenge(McpAuthContext(serverUrl = serverUrl, interactive = true), challenge)
        }
        assertNotNull(noLauncherError.authorizationUrl)
        assertEquals(setOf("tools:read"), noLauncherError.requiredScopes)
    }

    @Test
    fun credentialsRemainIsolatedAcrossResourcesAccountsAndScopes() = runTest {
        val clock = MutableTestClock()
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = createStandardOAuthTransport(),
            nowMillis = clock.asProvider(),
        )
        val expiry = clock.now + 3_600_000L
        provider.storeToken(
            OAuthTokenRecord("tok-alice-v1", "rt1", expiry, "Bearer", setOf("read"), issuer, "https://mcp.example.com/v1", "client-1"),
            account = "alice",
        )
        provider.storeToken(
            OAuthTokenRecord("tok-bob-v1", "rt2", expiry, "Bearer", setOf("read"), issuer, "https://mcp.example.com/v1", "client-1"),
            account = "bob",
        )
        provider.storeToken(
            OAuthTokenRecord("tok-alice-v2", "rt3", expiry, "Bearer", setOf("read", "write"), issuer, "https://mcp.example.com/v2", "client-1"),
            account = "alice",
        )

        assertEquals("Bearer tok-alice-v1", provider.authorizationHeader(McpAuthContext("https://mcp.example.com/v1", account = "alice")))
        assertEquals("Bearer tok-bob-v1", provider.authorizationHeader(McpAuthContext("https://mcp.example.com/v1", account = "bob")))
        assertEquals("Bearer tok-alice-v2", provider.authorizationHeader(McpAuthContext("https://mcp.example.com/v2", account = "alice")))
        assertNull(provider.authorizationHeader(McpAuthContext("https://mcp.example.com/v2", account = "bob")))
        assertNull(provider.authorizationHeader(McpAuthContext("https://mcp.example.com/v1", account = "alice", requiredScopes = setOf("write"))))
    }

    @Test
    fun secretsAreRedactedFromToStringAndErrorMessages() = runTest {
        val secretAccess = "sec-access-999"
        val secretRefresh = "sec-refresh-888"
        val secretClient = "sec-client-777"
        val pkce = PkceGenerator().generate()
        val token = OAuthTokenRecord(secretAccess, secretRefresh, null, "Bearer", setOf("read"), issuer, canonicalResource, "c1")
        val creds = OAuthClientCredentials("c1", secretClient, "client_secret_post")
        val cfg = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "c1", clientSecret = secretClient)
        val retry = McpAuthRetryDecision.Retry("Bearer $secretAccess")
        val callback = OAuthAuthorizationCallback(code = "auth-code-secret-555", state = "st-1")
        val store = InMemorySecretStore().also { it.put("k", secretAccess) }

        assertFalse(secretAccess in token.toString())
        assertFalse(secretRefresh in token.toString())
        assertFalse(secretClient in creds.toString())
        assertFalse(secretClient in cfg.toString())
        assertFalse(pkce.codeVerifier in pkce.toString())
        assertFalse(secretAccess in retry.toString())
        assertFalse("auth-code-secret-555" in callback.toString())
        assertFalse(secretAccess in store.toString())

        val leakingTransport = createStandardOAuthTransport(
            onToken = { params ->
                val leaked = "Bad secret=${params["client_secret"]} verifier=${params["code_verifier"]} Bearer $secretAccess"
                jsonHttpResponse("""{"error":"invalid_grant","error_description":"$leaked"}""", statusCode = 400)
            },
        )
        val provider = McpOAuth2Provider(
            config = cfg,
            http = leakingTransport,
            launcher = { OAuthAuthorizationCallback(code = "auth-code-secret-555", state = it.state) },
            pkceGenerator = PkceGenerator { ByteArray(it) { i -> (i + 7).toByte() } },
        )
        val fail = assertIs<McpAuthRetryDecision.Fail>(
            provider.onAuthChallenge(McpAuthContext(serverUrl), McpAuthChallenge.parse(401, """Bearer realm="mcp"""")),
        )
        assertFalse(secretClient in fail.message)
        assertFalse(secretAccess in fail.message)
        assertFalse("auth-code-secret-555" in fail.message)
        assertTrue(OAuthSecretRedactor.REDACTED in fail.message)
    }

    @Test
    fun endToEndMcpClientIntegratesWithMcpOAuth2ProviderFor401AndStepUp() = runTest {
        val clock = MutableTestClock()
        var mcpCalls = 0
        val oauthTransport = createStandardOAuthTransport(
            onOther = { req ->
                if (req.url == canonicalResource) {
                    mcpCalls++
                    when (req.headers["Authorization"]) {
                        null -> statusHttpResponse(401, headers = mapOf("WWW-Authenticate" to """Bearer scope="tools:read""""))
                        "Bearer access-from-code" -> jsonHttpResponse("""{"jsonrpc":"2.0","id":1,"result":{"tools":[]}}""")
                        else -> statusHttpResponse(401)
                    }
                } else {
                    statusHttpResponse(404)
                }
            },
        )
        val provider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = oauthTransport,
            launcher = { req -> OAuthAuthorizationCallback(code = "e2e-code", state = req.state) },
            nowMillis = clock.asProvider(),
        )
        val client = McpClient.http(
            url = canonicalResource,
            http = oauthTransport,
            clientName = "test-app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            authProvider = provider,
        )
        assertIs<McpCallOutcome.Complete>(client.listTools())
        assertEquals(2, mcpCalls)
    }

    @Test
    fun backgroundOAuthReconnectNeverInvokesLauncherAndPreservesAuthRequiredException() = runTest {
        val clock = MutableTestClock()
        var monotonicNow = 0L
        var serverUp = false
        var launcherCalls = 0
        val oauthTransport = createStandardOAuthTransport(
            onOther = { req ->
                if (req.url != canonicalResource) return@createStandardOAuthTransport statusHttpResponse(404)
                if (!serverUp) throw IOException("network unreachable")
                statusHttpResponse(401, headers = mapOf("WWW-Authenticate" to """Bearer realm="mcp", scope="tools:read""""))
            },
        )
        val oauthProvider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1"),
            http = oauthTransport,
            launcher = { req -> launcherCalls++; OAuthAuthorizationCallback("should-not-run", req.state) },
            nowMillis = clock.asProvider(),
        )
        val client = StreamableMcpClient(
            url = canonicalResource,
            headers = { emptyMap() },
            http = oauthTransport,
            clientName = "test-app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            unreachableCooldownMillis = 60_000L,
            nowMillis = { monotonicNow },
            retryScope = this,
            authProvider = oauthProvider,
        )
        assertFalse(client.connect().ok)
        serverUp = true
        monotonicNow = 61_000L
        assertFalse(client.connect().ok)
        yield()
        assertEquals(0, launcherCalls)

        val thrownByList = assertFailsWith<AuthRequiredException> { client.listTools(interactive = false) }
        assertEquals(401, thrownByList.challenge.statusCode)
        assertEquals(0, launcherCalls)
    }

    @Test
    fun toolProviderCatalogPreservesAuthRequiredExceptionWithoutWrapping() = runTest {
        val clock = MutableTestClock()
        var launcherCalls = 0
        val oauthTransport = createStandardOAuthTransport(
            onOther = { req ->
                if (req.url != canonicalResource) statusHttpResponse(404)
                else statusHttpResponse(401, headers = mapOf("WWW-Authenticate" to """Bearer realm="mcp", scope="tools:read""""))
            },
        )
        val oauthProvider = McpOAuth2Provider(
            config = McpOAuthConfig(redirectUri = "http://127.0.0.1/cb", clientId = "client-1", allowInteractiveAuth = false),
            http = oauthTransport,
            launcher = { req -> launcherCalls++; OAuthAuthorizationCallback("never", req.state) },
            nowMillis = clock.asProvider(),
        )
        val client = StreamableMcpClient(
            url = canonicalResource,
            headers = { emptyMap() },
            http = oauthTransport,
            clientName = "test-app",
            clientVersion = "1.0",
            protocolMode = McpProtocolMode.MODERN_2026,
            authProvider = oauthProvider,
        )
        val provider = McpToolProvider(client, serverId = "srv", catalog = McpToolCatalogStore())
        val thrown = assertFailsWith<AuthRequiredException> { provider.listTools() }
        assertEquals(401, thrown.challenge.statusCode)
        assertEquals(0, launcherCalls)
        provider.close()
    }

    private fun createStandardOAuthTransport(
        onToken: (suspend (Map<String, String>) -> HttpResponse)? = null,
        onOther: (suspend (HttpRequest) -> HttpResponse)? = null,
    ): FakeOAuthHttpTransport = FakeOAuthHttpTransport { req ->
        when (req.url) {
            "https://mcp.example.com/.well-known/oauth-protected-resource/v1/mcp" ->
                jsonHttpResponse(prmJson(canonicalResource, authServers = listOf(issuer)))
            "https://auth.example.com/.well-known/oauth-authorization-server" ->
                jsonHttpResponse(asMetadataJson(issuer = issuer))
            "https://auth.example.com/token" -> {
                val params = req.formParams()
                onToken?.invoke(params) ?: defaultTokenResponse(params)
            }
            else -> onOther?.invoke(req) ?: statusHttpResponse(404)
        }
    }

    private fun defaultTokenResponse(params: Map<String, String>): HttpResponse = when (params["grant_type"]) {
        "authorization_code" -> jsonHttpResponse(
            """{"access_token":"access-from-code","refresh_token":"refresh-from-code","expires_in":3600}""",
        )
        "refresh_token" -> jsonHttpResponse(
            """{"access_token":"refreshed-access-1","refresh_token":"refresh-rotated-1","expires_in":3600}""",
        )
        else -> statusHttpResponse(400)
    }
}
