package cc.noharry.agent.appserver.http

import android.content.Context
import cc.noharry.agent.appserver.runtime.AppHost
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink

/**
 * The server's HTTP transport (model services, MCP servers, downloads): it trusts the host's extra roots
 * ([AppHost.extraTrustRoots]) beside the system's.
 *
 * Some devices ship a trimmed system CA store that omits the roots behind a service's endpoint (for example DigiCert
 * Global Root G2 / TrustAsia), and OkHttp's default trust manager then rejects the TLS handshake. This transport's
 * trust manager takes both the system roots and the host's, so such a device reaches the service. Chains are verified
 * in full (PKIX). Being the server's own trust manager, it is not the one the host's `network_security_config` sets up:
 * that file's pins and per-domain trust do not apply to the server's connections.
 */
@cc.noharry.agent.appserver.AppServerPluginApi
class AppServerHttpTransport(
    context: Context,
    /** 0 lifts the limit on a whole call, for a long download; the read timeout still catches a stall. */
    private val callTimeoutSeconds: Long = CALL_TIMEOUT_SECONDS,
    /** False answers a redirect as it comes, for a server that may reach only the host it was given. */
    private val followRedirects: Boolean = true,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    private val appContext: Context = context.applicationContext ?: context
    private val client: OkHttpClient = buildClient(appContext)
    private val nonRetryableClient: OkHttpClient = client.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(followRedirects)
        .followSslRedirects(followRedirects)
        .build()
    private val strictNonRetryableClient: OkHttpClient by lazy { buildStrictNonRetryableClient(appContext) }

    /** Cancelling the collector cancels the call, so a caller's timeout ends a stalled stream at once. */
    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        streamWith(request, strictSingleAttempt = false)

    /** Cancelling the caller cancels the call (a timeout around it takes effect at once). */
    override suspend fun execute(request: HttpRequest): HttpResponse =
        executeWith(request, strictSingleAttempt = false)

    /**
     * Returns a view of this transport for strict single-attempt callers (e.g. MCP): non-retryable
     * requests run on an isolated zero-idle connection pool without redirect following or 307/308 replay,
     * while retryable requests keep normal pooling and [followRedirects].
     */
    internal fun forStrictSingleAttempt(): HttpTransport = StrictSingleAttemptView(this)

    internal fun streamWith(request: HttpRequest, strictSingleAttempt: Boolean): Flow<HttpEvent> =
        streamAppServerCall { clientFor(request, strictSingleAttempt).newCall(request.toOkHttpRequest()) }

    internal suspend fun executeWith(request: HttpRequest, strictSingleAttempt: Boolean): HttpResponse =
        suspendCancellableCoroutine { continuation ->
            val call = clientFor(request, strictSingleAttempt).newCall(request.toOkHttpRequest())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!continuation.isActive) return
                        val result = runCatching {
                            HttpResponse(it.code, it.headers.toMultimap(), it.body?.bytes() ?: ByteArray(0))
                        }
                        if (continuation.isActive) continuation.resumeWith(result)
                    }
                }
            })
        }

    private fun buildClient(context: Context): OkHttpClient =
        appServerHttpClient(context)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .apply { if (followRedirects) addInterceptor(OneShotRedirectInterceptor) }
            .build()

    // Built directly from [appServerHttpClient] (without [OneShotRedirectInterceptor]) with a zero-idle
    // pool so non-retryable MCP exchanges never draw a stale pooled socket or follow/replay 302/307/308.
    private fun buildStrictNonRetryableClient(context: Context): OkHttpClient =
        appServerHttpClient(context)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(0, 1L, TimeUnit.SECONDS))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private fun clientFor(request: HttpRequest, strictSingleAttempt: Boolean): OkHttpClient = when {
        request.retryable -> client
        strictSingleAttempt || request.hasMcpProtocolHeaders() -> strictNonRetryableClient
        else -> nonRetryableClient
    }

    private fun HttpRequest.toOkHttpRequest(): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.addHeader(name, value) }
        val methodName = method.uppercase()
        val requestBody = when (methodName) {
            "GET", "HEAD" -> null
            "OPTIONS" -> body?.let { if (retryable) it.toRequestBody() else OneShotByteArrayRequestBody(it) }
            else -> {
                val payload = body ?: ByteArray(0)
                if (retryable) payload.toRequestBody() else OneShotByteArrayRequestBody(payload)
            }
        }
        return builder.method(methodName, requestBody).build()
    }

    private companion object {
        internal const val CONNECT_TIMEOUT_SECONDS = 30L
        internal const val WRITE_TIMEOUT_SECONDS = 60L
        internal const val READ_TIMEOUT_SECONDS = 180L
        internal const val CALL_TIMEOUT_SECONDS = 240L
    }
}

private sealed interface AppServerStreamItem {
    data class Event(val event: HttpEvent) : AppServerStreamItem
    data class Failure(val error: Throwable) : AppServerStreamItem
}

internal fun streamAppServerCall(callFactory: () -> Call): Flow<HttpEvent> =
    flow<AppServerStreamItem> {
        executeStreamingCall(callFactory()) { event -> emit(AppServerStreamItem.Event(event)) }
    }.catch { cause ->
        if (cause is CancellationException) throw cause
        currentCoroutineContext().ensureActive()
        emit(AppServerStreamItem.Failure(cause))
    }.flowOn(Dispatchers.IO).transform { item ->
        when (item) {
            is AppServerStreamItem.Event -> emit(item.event)
            is AppServerStreamItem.Failure -> {
                currentCoroutineContext().ensureActive()
                throw item.error
            }
        }
    }

private suspend fun executeStreamingCall(
    call: Call,
    emitEvent: suspend (HttpEvent) -> Unit,
) {
    coroutineScope {
        // Cancelled with this coroutine even while the read below blocks; cancelling the call ends that read.
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { resp ->
                emitEvent(HttpEvent.Response(resp.code, resp.headers.toMultimap()))
                val source = resp.body?.source()
                if (source != null) {
                    val buffer = Buffer()
                    while (source.read(buffer, APP_SERVER_STREAM_CHUNK_SIZE) != -1L) {
                        val bytes = buffer.readByteArray()
                        if (bytes.isNotEmpty()) emitEvent(HttpEvent.Data(bytes))
                    }
                }
                emitEvent(HttpEvent.Done)
            }
        } finally {
            canceller.cancel()
        }
    }
}

private const val APP_SERVER_STREAM_CHUNK_SIZE = 8192L

private class StrictSingleAttemptView(
    private val delegate: AppServerHttpTransport,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        delegate.streamWith(request, strictSingleAttempt = true)

    override suspend fun execute(request: HttpRequest): HttpResponse =
        delegate.executeWith(request, strictSingleAttempt = true)
}

private fun HttpRequest.hasMcpProtocolHeaders(): Boolean = headers.keys.any { key ->
    key.equals("MCP-Protocol-Version", ignoreCase = true) ||
        key.equals("Mcp-Method", ignoreCase = true)
}

/**
 * Non-replayable request body for non-idempotent HTTP methods so OkHttp's `RetryAndFollowUpInterceptor` never
 * silently replays a POST on HTTP 503 (`Retry-After: 0`), HTTP 408, HTTP 421, or connection-reuse failure.
 */
private class OneShotByteArrayRequestBody(internal val bytes: ByteArray) : RequestBody() {
    override fun contentType(): MediaType? = null
    override fun contentLength(): Long = bytes.size.toLong()
    override fun isOneShot(): Boolean = true
    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}

/**
 * Re-applies explicit 307/308 redirects when [AppServerHttpTransport.followRedirects] is enabled without relaxing
 * one-shot protection against implicit HTTP 503 / connection-failure replays.
 */
private object OneShotRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = chain.request()
        var response = chain.proceed(currentRequest)
        var redirects = 0
        while (response.code == HTTP_TEMP_REDIRECT || response.code == HTTP_PERM_REDIRECT) {
            val body = currentRequest.body as? OneShotByteArrayRequestBody ?: return response
            val location = response.header("Location") ?: return response
            val targetUrl = response.request.url.resolve(location) ?: return response
            if (++redirects > MAX_REDIRECTS) {
                response.close()
                throw ProtocolException("Too many follow-up requests: $redirects")
            }
            val nextRequest = buildRedirectedRequest(currentRequest, targetUrl, body.bytes)
            response.close()
            currentRequest = nextRequest
            response = chain.proceed(currentRequest)
        }
        return response
    }

    private fun buildRedirectedRequest(request: Request, targetUrl: HttpUrl, bytes: ByteArray): Request {
        val builder = request.newBuilder().url(targetUrl).method(request.method, OneShotByteArrayRequestBody(bytes))
        if (!sameOrigin(request.url, targetUrl)) {
            builder.removeHeader("Authorization")
            builder.removeHeader("Cookie")
        }
        return builder.build()
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

    private const val HTTP_TEMP_REDIRECT = 307
    private const val HTTP_PERM_REDIRECT = 308
    private const val MAX_REDIRECTS = 20
}

/**
 * An OkHttp builder trusting the system roots plus the host's ([AppHost.extraTrustRoots]), as [AppServerHttpTransport]
 * does; also what WebSockets and plugin packages' scripts connect with. Builders share one client's connection pool and
 * dispatcher, and the trust is built once per process.
 */
@cc.noharry.agent.appserver.AppServerPluginApi
fun appServerHttpClient(context: Context): OkHttpClient.Builder = sharedBaseClient(context).newBuilder()

@Volatile private var baseClient: OkHttpClient? = null

private fun sharedBaseClient(context: Context): OkHttpClient = baseClient ?: synchronized(AppServerHttpTransport::class) {
    baseClient ?: run {
        val trustManager = trustManagerWithExtraCas(context.applicationContext)
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        OkHttpClient.Builder().sslSocketFactory(sslContext.socketFactory, trustManager).build().also { baseClient = it }
    }
}

/**
 * The platform's own path validation (PKIX), over a key store holding the system roots and the host's extra ones. Some
 * devices trim the system store and do not apply a network_security_config's extra roots everywhere, so the roots are
 * loaded here; every chain is still verified link by link up to one of them.
 */
private fun trustManagerWithExtraCas(context: Context): X509TrustManager {
    val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
    system.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()?.acceptedIssuers.orEmpty()
        .forEachIndexed { index, root -> roots.setCertificateEntry("system-$index", root) }
    AppHost.extraTrustRoots?.let { pem ->
        context.resources.openRawResource(pem).use { input: InputStream ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).filterIsInstance<X509Certificate>()
                .forEachIndexed { index, root -> roots.setCertificateEntry("host-$index", root) }
        }
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
}
