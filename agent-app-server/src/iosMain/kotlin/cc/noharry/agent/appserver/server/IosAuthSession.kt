package cc.noharry.agent.appserver.server

import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.coroutines.resume
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AuthenticationServices.ASWebAuthenticationPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASWebAuthenticationSession
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodeCanceledLogin
import platform.Foundation.NSURL
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** Request parameters for launching an interactive iOS browser authentication session (OAuth 2.1 / PKCE). */
data class IosAuthSessionRequest(
    val authorizationUrl: String,
    val callbackUrlScheme: String,
    val prefersEphemeralWebBrowserSession: Boolean = false,
) {
    init {
        require(authorizationUrl.isNotBlank()) { "authorizationUrl must not be blank." }
        require(callbackUrlScheme.isNotBlank()) { "callbackUrlScheme must not be blank." }
    }
}

/** Outcome of an interactive iOS authentication session. */
sealed interface IosAuthSessionResult {
    data class Callback(val callbackUrl: String) : IosAuthSessionResult

    data object Cancelled : IosAuthSessionResult

    data class Failed(
        val message: String,
        val errorCode: Long? = null,
    ) : IosAuthSessionResult
}

/**
 * Interactive iOS authentication session hook injected by the host app (typically backed by
 * Apple `ASWebAuthenticationSession` with a UIWindow presentation anchor).
 */
fun interface IosAuthSessionLauncher {
    suspend fun authenticate(request: IosAuthSessionRequest): IosAuthSessionResult
}

/**
 * Default `ASWebAuthenticationSession`-backed [IosAuthSessionLauncher].
 *
 * Hosts supply a [presentationContextProvider] returning their active UIWindow anchor. When no
 * presentation context is available (such as headless or background execution), [authenticate]
 * fails safely with [IosAuthSessionResult.Failed] instead of crashing UIKit.
 */
@OptIn(ExperimentalForeignApi::class)
class AsWebAuthenticationSessionLauncher(
    private val presentationContextProvider: () -> ASWebAuthenticationPresentationContextProvidingProtocol? = { null },
) : IosAuthSessionLauncher {
    override suspend fun authenticate(request: IosAuthSessionRequest): IosAuthSessionResult {
        val url = NSURL.URLWithString(request.authorizationUrl)
            ?: return IosAuthSessionResult.Failed("Invalid authorization URL: ${request.authorizationUrl}")
        val provider = presentationContextProvider()
            ?: return IosAuthSessionResult.Failed(
                "No ASWebAuthenticationPresentationContextProviding anchor is available for interactive auth.",
            )
        return launchSession(url, request, provider)
    }

    private suspend fun launchSession(
        url: NSURL,
        request: IosAuthSessionRequest,
        provider: ASWebAuthenticationPresentationContextProvidingProtocol,
    ): IosAuthSessionResult = suspendCancellableCoroutine { continuation ->
        val lock = PlatformReentrantLock()
        var activeSession: ASWebAuthenticationSession? = null
        var cancelled = false
        continuation.invokeOnCancellation {
            val sessionToCancel = lock.withLock {
                cancelled = true
                activeSession
            }
            if (sessionToCancel != null) {
                dispatch_async(dispatch_get_main_queue()) { sessionToCancel.cancel() }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (lock.withLock { cancelled } || !continuation.isActive) return@dispatch_async
            val session = ASWebAuthenticationSession(
                uRL = url,
                callbackURLScheme = request.callbackUrlScheme,
            ) { callbackUrl, error ->
                if (!continuation.isActive) return@ASWebAuthenticationSession
                val result = when {
                    callbackUrl != null -> IosAuthSessionResult.Callback(callbackUrl.absoluteString.orEmpty())
                    error?.code == ASWebAuthenticationSessionErrorCodeCanceledLogin -> IosAuthSessionResult.Cancelled
                    else -> IosAuthSessionResult.Failed(
                        message = error?.localizedDescription ?: "Authentication session failed.",
                        errorCode = error?.code,
                    )
                }
                continuation.resume(result)
            }
            session.prefersEphemeralWebBrowserSession = request.prefersEphemeralWebBrowserSession
            session.presentationContextProvider = provider
            lock.withLock { activeSession = session }
            if (!session.start() && continuation.isActive) {
                continuation.resume(IosAuthSessionResult.Failed("ASWebAuthenticationSession failed to start."))
            }
        }
    }
}
