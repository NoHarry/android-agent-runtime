package cc.noharry.agent.mcp.interaction

import cc.noharry.agent.mcp.McpServerNotification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class McpElicitationUrlPolicyTest {
    @Test
    fun allowsHttpsAndRejectsLoopbackHttpUnlessExplicitlyEnabled() {
        val strictPolicy = McpElicitationUrlPolicy()
        assertIs<McpValidationResult.Valid>(strictPolicy.validate("https://auth.example.com/connect?state=abc"))
        assertIs<McpValidationResult.Valid>(strictPolicy.validate("https://auth.example.com:8443/path#done"))

        val rejectedLocalhost = assertIs<McpValidationResult.Invalid>(strictPolicy.validate("http://localhost:8080/cb"))
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, rejectedLocalhost.errors.single().code)

        val rejectedIp = assertIs<McpValidationResult.Invalid>(strictPolicy.validate("http://127.0.0.1:9000/cb"))
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, rejectedIp.errors.single().code)

        val loopbackPolicy = McpElicitationUrlPolicy(allowLoopbackHttp = true)
        assertIs<McpValidationResult.Valid>(loopbackPolicy.validate("http://localhost:8080/cb"))
        assertIs<McpValidationResult.Valid>(loopbackPolicy.validate("http://127.0.0.1/cb"))
        assertIs<McpValidationResult.Valid>(loopbackPolicy.validate("http://[::1]:3000/cb"))

        val nonLoopback = assertIs<McpValidationResult.Invalid>(loopbackPolicy.validate("http://example.com/login"))
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, nonLoopback.errors.single().code)

        val spoofedLocalhost = assertIs<McpValidationResult.Invalid>(loopbackPolicy.validate("http://localhost.evil.com/login"))
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, spoofedLocalhost.errors.single().code)
    }

    @Test
    fun rejectsDangerousSchemesUserinfoAndMalformedUrls() {
        val policy = McpElicitationUrlPolicy(allowLoopbackHttp = true)
        val forbiddenUrls = listOf(
            "javascript:alert(1)",
            "JAVASCRIPT:void(0)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "intent://scan/#Intent;scheme=zxing;end",
            "vbscript:msgbox(1)",
            "ftp://files.example.com/secret",
        )
        forbiddenUrls.forEach { bad ->
            val res = assertIs<McpValidationResult.Invalid>(policy.validate(bad), "Expected rejection for $bad")
            assertEquals(McpValidationErrorCodes.DISALLOWED_URL_SCHEME, res.errors.single().code, "Wrong code for $bad")
        }

        val userinfoUrls = listOf(
            "https://user:secret@auth.example.com/login",
            "https://trusted.example.com@evil.com/login",
            "https://@auth.example.com/login",
        )
        userinfoUrls.forEach { bad ->
            val res = assertIs<McpValidationResult.Invalid>(policy.validate(bad), "Expected userinfo rejection for $bad")
            assertEquals(McpValidationErrorCodes.URL_USERINFO_NOT_ALLOWED, res.errors.single().code, "Wrong code for $bad")
        }

        val malformedUrls = listOf(
            "",
            "   ",
            "https://auth.example.com/bad path",
            "https://auth.example.com/\r\nX-Inject: 1",
            "https://evil.com\\@trusted.com/login",
            "https:///only-path",
            "https://auth.example.com:99999/login",
            "https://auth.example.com:0/login",
            "https://auth.example.com/%ZZ",
        )
        malformedUrls.forEach { bad ->
            val res = assertIs<McpValidationResult.Invalid>(policy.validate(bad), "Expected malformed rejection for $bad")
            assertEquals(McpValidationErrorCodes.INVALID_URL, res.errors.single().code, "Wrong code for $bad")
        }
    }

    @Test
    fun enforcesHostAllowlistWildcardsAndCallbackVerification() {
        val policy = McpElicitationUrlPolicy(
            allowedHosts = setOf("auth.example.com", "*.trusted.io"),
            callbackVerifier = { parsed -> parsed.queryParam("redirect_uri")?.startsWith("https://app.local/") == true },
        )

        assertIs<McpValidationResult.Valid>(
            policy.validate("https://AUTH.EXAMPLE.COM/oauth?redirect_uri=https%3A%2F%2Fapp.local%2Fcb"),
        )
        assertIs<McpValidationResult.Valid>(
            policy.validate("https://sso.trusted.io/login?redirect_uri=https%3A%2F%2Fapp.local%2Fcb"),
        )

        val apexBlocked = assertIs<McpValidationResult.Invalid>(
            policy.validate("https://trusted.io/login?redirect_uri=https%3A%2F%2Fapp.local%2Fcb"),
        )
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_HOST, apexBlocked.errors.single().code)

        val suffixSpoof = assertIs<McpValidationResult.Invalid>(
            policy.validate("https://eviltrusted.io/login?redirect_uri=https%3A%2F%2Fapp.local%2Fcb"),
        )
        assertEquals(McpValidationErrorCodes.DISALLOWED_URL_HOST, suffixSpoof.errors.single().code)

        val badCallbackParam = assertIs<McpValidationResult.Invalid>(
            policy.validate("https://auth.example.com/oauth?redirect_uri=https%3A%2F%2Fevil.com%2Fsteal"),
        )
        assertEquals(McpValidationErrorCodes.URL_CALLBACK_MISMATCH, badCallbackParam.errors.single().code)

        assertIs<McpValidationResult.Valid>(
            policy.validateCallback(
                callbackUrl = "myapp://callback?elicitationId=el-42",
                expectedElicitationId = "el-42",
                allowedCallbackSchemes = setOf("https", "myapp"),
            ),
        )
        val mismatchCb = assertIs<McpValidationResult.Invalid>(
            policy.validateCallback(
                callbackUrl = "https://app.local/cb?elicitationId=wrong",
                expectedElicitationId = "el-42",
            ),
        )
        assertEquals(McpValidationErrorCodes.URL_CALLBACK_MISMATCH, mismatchCb.errors.single().code)
    }

    @Test
    fun completionTrackerCorrelatesElicitationCompleteHandlesUnknownDuplicatesAndTimeout() = runTest {
        val tracker = McpElicitationCompletionTracker()
        val req = McpInputRequest(mode = McpInputMode.URL, message = "Sign in", url = "https://auth.example.com", elicitationId = "el-1")
        tracker.register("el-1", req)
        assertTrue(tracker.isPending("el-1"))
        assertFailsWith<IllegalStateException> { tracker.register("el-1", req) }

        val waiter = async(start = CoroutineStart.UNDISPATCHED) { tracker.awaitCompletion("el-1", timeoutMillis = 5_000L) }
        assertFalse(tracker.onNotification(McpServerNotification.Custom("notifications/other", buildJsonObject { put("elicitationId", "el-1") })))
        assertFalse(tracker.onCompleteNotification(buildJsonObject { put("elicitationId", "unknown-id") }))

        val delivered = tracker.onNotification(
            McpServerNotification.Custom(
                method = McpElicitationCompletionTracker.NOTIFICATIONS_ELICITATION_COMPLETE,
                params = buildJsonObject { put("elicitationId", "el-1"); put("status", "ok") },
            ),
        )
        assertTrue(delivered)
        assertFalse(tracker.onCompleteNotification(buildJsonObject { put("elicitationId", "el-1") }))

        val event = assertNotNull(waiter.await())
        assertEquals("el-1", event.elicitationId)
        assertFalse(tracker.isPending("el-1"))

        tracker.register("el-early", req.copy(elicitationId = "el-early"))
        assertTrue(tracker.onCompleteNotification(buildJsonObject { put("elicitationId", "el-early") }))
        assertEquals("el-early", assertNotNull(tracker.awaitCompletion("el-early")).elicitationId)

        tracker.register("el-timeout", req.copy(elicitationId = "el-timeout"))
        assertNull(tracker.awaitCompletion("el-timeout", timeoutMillis = 10L))
        assertFalse(tracker.isPending("el-timeout"))
    }
}
