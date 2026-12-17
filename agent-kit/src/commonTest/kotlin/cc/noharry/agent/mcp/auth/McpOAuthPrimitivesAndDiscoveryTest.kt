package cc.noharry.agent.mcp.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class McpOAuthPrimitivesAndDiscoveryTest {
    @Test
    fun resourceUriCanonicalizationPreservesPathAndRejectsInvalidSchemes() {
        assertEquals(
            "https://mcp.example.com/api/v1/mcp",
            McpResourceUri.canonicalize("HTTPS://MCP.Example.COM:443/api/v1/mcp#section"),
        )
        assertEquals(
            "https://mcp.example.com/api/v1/mcp/",
            McpResourceUri.canonicalize("https://mcp.example.com:443/api/v1/mcp/#frag"),
        )
        assertEquals(
            "https://mcp.example.com:8443/rpc?tenant=a",
            McpResourceUri.canonicalize("https://MCP.example.com:8443/rpc?tenant=a#top"),
        )
        assertEquals(
            "http://localhost/mcp",
            McpResourceUri.canonicalize("HTTP://LOCALHOST:80/mcp#x"),
        )
        assertEquals(
            "http://[::1]:9000/rpc",
            McpResourceUri.canonicalize("http://[::1]:9000/rpc#frag"),
        )
        assertFailsWith<IllegalArgumentException> { McpResourceUri.canonicalize("ftp://mcp.example.com/rpc") }
        assertFailsWith<IllegalArgumentException> { McpResourceUri.canonicalize("javascript:alert(1)") }
        assertFailsWith<IllegalArgumentException> { McpResourceUri.canonicalize("https://user:pass@mcp.example.com/rpc") }
        assertFailsWith<IllegalArgumentException> { McpResourceUri.canonicalize("mcp.example.com/rpc") }
    }

    @Test
    fun httpsEnforcementAllowsOnlyLoopbackForPlainHttp() {
        assertTrue(McpResourceUri.isSecureUrl("https://auth.example.com"))
        assertTrue(McpResourceUri.isSecureUrl("http://localhost:8080/oauth"))
        assertTrue(McpResourceUri.isSecureUrl("http://127.0.0.1:9090/oauth"))
        assertTrue(McpResourceUri.isSecureUrl("http://[::1]:9090/oauth"))
        assertFalse(McpResourceUri.isSecureUrl("http://auth.example.com"))
        assertFalse(McpResourceUri.isSecureUrl("http://localhost.evil.com"))
        assertFalse(McpResourceUri.isSecureUrl("http://127.0.0.1.evil.com"))
        assertFailsWith<IllegalArgumentException> { McpResourceUri.requireSecureUrl("http://remote.example.com/token") }
    }

    @Test
    fun pkceGeneratorMatchesRfc7636VectorAndProducesValidVerifiers() {
        // RFC 7636 Appendix B test vector.
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        val rfcVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals(expectedChallenge, PkceGenerator.deriveS256Challenge(rfcVerifier))

        val generator = PkceGenerator()
        val pair1 = generator.generate()
        val pair2 = generator.generate(byteLength = 64)
        assertEquals("S256", pair1.codeChallengeMethod)
        assertTrue(pair1.codeVerifier.length in 43..128)
        assertTrue(pair2.codeVerifier.length in 43..128)
        assertFalse('=' in pair1.codeVerifier)
        assertFalse('=' in pair1.codeChallenge)
        assertEquals(PkceGenerator.deriveS256Challenge(pair1.codeVerifier), pair1.codeChallenge)
        assertNotEquals(pair1.codeVerifier, pair2.codeVerifier)
        assertNotEquals(generator.generateState(), generator.generateState())
    }

    @Test
    fun wwwAuthenticateParsesMultiChallengeBearerParameters() {
        val header = """Basic realm="legacy", Bearer realm="mcp", error="insufficient_scope", """ +
            """error_description="Need \"write\" access", scope="tools:read tools:write", """ +
            """resource_metadata="https://mcp.example.com/.well-known/oauth-protected-resource/v1""""
        val challenge = McpAuthChallenge.parse(403, header)
        assertEquals("Bearer", challenge.scheme)
        assertEquals("mcp", challenge.realm)
        assertTrue(challenge.isInsufficientScope)
        assertEquals("""Need "write" access""", challenge.errorDescription)
        assertEquals(setOf("tools:read", "tools:write"), challenge.requiredScopes)
        assertEquals(
            "https://mcp.example.com/.well-known/oauth-protected-resource/v1",
            challenge.resourceMetadataUrl,
        )
    }

    @Test
    fun rfc9728DiscoveryPrefersHeaderThenPathAwareThenRootFallback() = runTest {
        val resource = "https://mcp.example.com/api/v1/mcp"
        val headerUrl = "https://mcp.example.com/custom/prm.json"
        val headerTransport = FakeOAuthHttpTransport { req ->
            if (req.url == headerUrl) jsonHttpResponse(prmJson(resource)) else statusHttpResponse(404)
        }
        val challenge = McpAuthChallenge.parse(401, """Bearer resource_metadata="$headerUrl"""")
        val headerPrm = OAuthMetadataDiscovery(headerTransport).discoverProtectedResource(resource, challenge)
        assertEquals(headerUrl, headerPrm.metadataUrl)
        assertEquals(listOf(headerUrl), headerTransport.requests.map { it.url })

        val pathAwareUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/api/v1/mcp"
        val rootUrl = "https://mcp.example.com/.well-known/oauth-protected-resource"
        val pathTransport = FakeOAuthHttpTransport { req ->
            if (req.url == pathAwareUrl) jsonHttpResponse(prmJson(resource)) else statusHttpResponse(404)
        }
        val pathPrm = OAuthMetadataDiscovery(pathTransport).discoverProtectedResource(resource)
        assertEquals(pathAwareUrl, pathPrm.metadataUrl)
        assertEquals(listOf(pathAwareUrl), pathTransport.requests.map { it.url })

        val rootTransport = FakeOAuthHttpTransport { req ->
            if (req.url == rootUrl) jsonHttpResponse(prmJson(resource)) else statusHttpResponse(404)
        }
        val rootPrm = OAuthMetadataDiscovery(rootTransport).discoverProtectedResource(resource)
        assertEquals(rootUrl, rootPrm.metadataUrl)
        assertEquals(listOf(pathAwareUrl, rootUrl), rootTransport.requests.map { it.url })
    }

    @Test
    fun rfc9728RejectsResourceMismatchAndInsecureHeaderUrl() = runTest {
        val target = "https://mcp.example.com/api/v1/mcp"
        val mismatchTransport = FakeOAuthHttpTransport {
            // Silently stripping /api/v1/mcp must be rejected.
            jsonHttpResponse(prmJson("https://mcp.example.com"))
        }
        val mismatch = assertFailsWith<McpOAuthException> {
            OAuthMetadataDiscovery(mismatchTransport).discoverProtectedResource(target)
        }
        assertEquals(OAuthErrorCode.RESOURCE_MISMATCH, mismatch.code)

        val insecureChallenge = McpAuthChallenge.parse(
            401,
            """Bearer resource_metadata="http://evil.example.com/.well-known/oauth-protected-resource"""",
        )
        val insecure = assertFailsWith<McpOAuthException> {
            OAuthMetadataDiscovery(mismatchTransport).discoverProtectedResource(target, insecureChallenge)
        }
        assertEquals(OAuthErrorCode.INSECURE_ENDPOINT, insecure.code)
    }

    @Test
    fun rfc8414PathAwareInsertionAndOidcFallbackWorkCorrectly() = runTest {
        val issuer = "https://auth.example.com/tenants/acme"
        val rfc8414Path = "https://auth.example.com/.well-known/oauth-authorization-server/tenants/acme"
        val oidcInsert = "https://auth.example.com/.well-known/openid-configuration/tenants/acme"
        val oidcAppend = "https://auth.example.com/tenants/acme/.well-known/openid-configuration"

        val oidcFallbackTransport = FakeOAuthHttpTransport { req ->
            if (req.url == oidcAppend) jsonHttpResponse(asMetadataJson(issuer = issuer)) else statusHttpResponse(404)
        }
        val meta = OAuthMetadataDiscovery(oidcFallbackTransport).discoverAuthorizationServer(issuer)
        assertEquals(issuer, meta.issuer)
        assertEquals(oidcAppend, meta.metadataUrl)
        assertEquals(listOf(rfc8414Path, oidcInsert, oidcAppend), oidcFallbackTransport.requests.map { it.url })

        val rootIssuer = "https://auth.example.com"
        val rootOidcTransport = FakeOAuthHttpTransport { req ->
            if (req.url == "https://auth.example.com/.well-known/openid-configuration") {
                jsonHttpResponse(asMetadataJson(issuer = rootIssuer, codeChallengeMethods = null))
            } else {
                statusHttpResponse(404)
            }
        }
        val rootMeta = OAuthMetadataDiscovery(rootOidcTransport).discoverAuthorizationServer(rootIssuer)
        assertEquals(rootIssuer, rootMeta.issuer)
        assertNull(rootMeta.codeChallengeMethodsSupported)
    }

    @Test
    fun discoveryRejectsIssuerMismatchMissingS256AndPlainHttpRemoteAuthServer() = runTest {
        val mismatchTransport = FakeOAuthHttpTransport {
            jsonHttpResponse(asMetadataJson(issuer = "https://spoofed.example.com"))
        }
        val mismatch = assertFailsWith<McpOAuthException> {
            OAuthMetadataDiscovery(mismatchTransport).discoverAuthorizationServer("https://auth.example.com")
        }
        assertEquals(OAuthErrorCode.ISSUER_MISMATCH, mismatch.code)
        // Must abort immediately without falling back to OIDC after mismatched RFC 8414 response.
        assertEquals(1, mismatchTransport.requests.size)

        val noS256Transport = FakeOAuthHttpTransport {
            jsonHttpResponse(asMetadataJson(codeChallengeMethods = listOf("plain")))
        }
        val pkceError = assertFailsWith<McpOAuthException> {
            OAuthMetadataDiscovery(noS256Transport).discoverAuthorizationServer("https://auth.example.com")
        }
        assertEquals(OAuthErrorCode.PKCE_UNSUPPORTED, pkceError.code)

        val httpRemoteError = assertFailsWith<McpOAuthException> {
            OAuthMetadataDiscovery(noS256Transport).discoverAuthorizationServer("http://auth.example.com")
        }
        assertEquals(OAuthErrorCode.INSECURE_ENDPOINT, httpRemoteError.code)

        val loopbackTransport = FakeOAuthHttpTransport {
            jsonHttpResponse(asMetadataJson(issuer = "http://127.0.0.1:8080"))
        }
        val loopbackMeta = OAuthMetadataDiscovery(loopbackTransport).discoverAuthorizationServer("http://127.0.0.1:8080")
        assertEquals("http://127.0.0.1:8080", loopbackMeta.issuer)
    }

    @Test
    fun clientRegistrationPrefersPreconfiguredThenClientIdMetadataDocument() = runTest {
        val store = InMemorySecretStore()
        var dcrCalls = 0
        val transport = FakeOAuthHttpTransport {
            dcrCalls++
            statusHttpResponse(500)
        }
        val registrar = OAuthClientRegistrar(transport, store)
        val cimdAs = AuthorizationServerMetadata(
            issuer = "https://auth.example.com",
            authorizationEndpoint = "https://auth.example.com/authorize",
            tokenEndpoint = "https://auth.example.com/token",
            registrationEndpoint = "https://auth.example.com/register",
            clientIdMetadataDocumentSupported = true,
        )
        val p1 = registrar.resolveClient(
            McpOAuthConfig(
                redirectUri = "http://127.0.0.1/cb",
                clientId = "static-client",
                clientMetadataDocumentUrl = "https://app.example.com/oauth/client.json",
            ),
            cimdAs,
        )
        assertEquals("static-client", p1.clientId)
        assertEquals(OAuthClientSource.PRECONFIGURED, p1.source)

        val p2 = registrar.resolveClient(
            McpOAuthConfig(
                redirectUri = "http://127.0.0.1/cb",
                clientMetadataDocumentUrl = "https://app.example.com/oauth/client.json",
            ),
            cimdAs,
        )
        assertEquals("https://app.example.com/oauth/client.json", p2.clientId)
        assertEquals(OAuthClientSource.CLIENT_ID_METADATA_DOCUMENT, p2.source)
        assertEquals(0, dcrCalls)

        val insecureCimd = assertFailsWith<McpOAuthException> {
            registrar.resolveClient(
                McpOAuthConfig(
                    redirectUri = "http://127.0.0.1/cb",
                    clientMetadataDocumentUrl = "http://app.example.com/oauth/client.json",
                ),
                cimdAs,
            )
        }
        assertEquals(OAuthErrorCode.INSECURE_ENDPOINT, insecureCimd.code)
    }

    @Test
    fun clientRegistrationFallsBackToDcrAndPersistsCredentialsInSecretStore() = runTest {
        val store = InMemorySecretStore()
        var dcrCalls = 0
        val transport = FakeOAuthHttpTransport { req ->
            if (req.url.endsWith("/register")) {
                dcrCalls++
                jsonHttpResponse("""{"client_id":"dcr-client-1","client_secret":"dcr-secret-1"}""", statusCode = 201)
            } else {
                statusHttpResponse(404)
            }
        }
        val registrar = OAuthClientRegistrar(transport, store)
        val dcrAs = AuthorizationServerMetadata(
            issuer = "https://auth.example.com",
            authorizationEndpoint = "https://auth.example.com/authorize",
            tokenEndpoint = "https://auth.example.com/token",
            registrationEndpoint = "https://auth.example.com/register",
            clientIdMetadataDocumentSupported = false,
        )
        val config = McpOAuthConfig(
            redirectUri = "http://127.0.0.1/cb",
            clientMetadataDocumentUrl = "https://app.example.com/oauth/client.json",
        )
        val first = registrar.resolveClient(config, dcrAs)
        val second = registrar.resolveClient(config, dcrAs)
        assertEquals("dcr-client-1", first.clientId)
        assertEquals("dcr-secret-1", first.clientSecret)
        assertEquals(OAuthClientSource.DYNAMIC_REGISTRATION, first.source)
        assertEquals(first, second)
        assertEquals(1, dcrCalls)
        assertTrue(OAuthClientRegistrar.dcrStorageKey(dcrAs.issuer, config.redirectUri) in store.keys())
    }

    @Test
    fun credentialKeyNormalizationIsolatesDimensionsAndNormalizesScopesAndUri() {
        val k1 = OAuthCredentialKey(
            issuer = "https://auth.example.com",
            canonicalResource = "HTTPS://MCP.Example.COM:443/v1/mcp#frag",
            clientId = "cid-1",
            account = "alice",
            grantedScopes = setOf("tools:write", "tools:read"),
        )
        val k2 = OAuthCredentialKey(
            issuer = "https://auth.example.com",
            canonicalResource = "https://mcp.example.com/v1/mcp",
            clientId = "cid-1",
            account = "alice",
            grantedScopes = setOf("tools:read", "tools:write"),
        )
        assertEquals(k1.storageKey(), k2.storageKey())
        assertNotEquals(k1.storageKey(), k1.copy(account = "bob").storageKey())
        assertNotEquals(k1.storageKey(), k1.copy(canonicalResource = "https://mcp.example.com/v2/mcp").storageKey())
        assertNotEquals(k1.storageKey(), k1.copy(issuer = "https://auth2.example.com").storageKey())
        assertNotEquals(k1.storageKey(), k1.copy(clientId = "cid-2").storageKey())
        assertNotEquals(k1.storageKey(), k1.copy(grantedScopes = setOf("tools:read")).storageKey())
    }
}
