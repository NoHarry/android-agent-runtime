package cc.noharry.agent.transport

import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink

/**
 * [HttpTransport] over OkHttp. It waits up to [readTimeoutMillis] between bytes (300 s: a model's whole answer comes as
 * one response unless streamed, and a thinking model may say nothing for a while), [connectTimeoutMillis] to connect
 * (10 s), both positive, and goes through [proxy] when the host gives one; HTTP/2 pings find a dead connection. A call ends as soon as
 * the coroutine that made it is cancelled. A host that needs more of its HTTP client (interceptors, certificate
 * pinning) implements [HttpTransport] over its own.
 */
class OkHttpHttpTransport @JvmOverloads constructor(
    connectTimeoutMillis: Long = CONNECT_TIMEOUT_MILLIS,
    readTimeoutMillis: Long = READ_TIMEOUT_MILLIS,
    proxy: Proxy? = null,
) : HttpTransport {
    private val calls: OkHttpCalls

    override val supportsStreaming: Boolean = true

    init {
        require(connectTimeoutMillis > 0 && readTimeoutMillis > 0) { "HTTP timeouts must be positive." }
        val isDefault = connectTimeoutMillis == CONNECT_TIMEOUT_MILLIS && readTimeoutMillis == READ_TIMEOUT_MILLIS && proxy == null
        // A client of its own still shares the default one's connections and threads.
        calls = if (isDefault) DefaultOkHttpTransport else OkHttpCalls(
            DefaultOkHttpTransport.client.newBuilder()
                .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
                .proxy(proxy)
                .build(),
        )
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        calls.streamFlow(request, strictSingleAttempt = false)

    override suspend fun execute(request: HttpRequest): HttpResponse =
        calls.execute(request, strictSingleAttempt = false)

    internal fun strictSingleAttemptView(): HttpTransport = StrictSingleAttemptOkHttpTransport(calls)
}

internal actual fun HttpTransport.forStrictSingleAttempt(): HttpTransport =
    when (this) {
        is OkHttpHttpTransport -> strictSingleAttemptView()
        is CustomClientOkHttpTransport -> StrictSingleAttemptOkHttpTransport(calls)
        else -> this
    }

internal fun okHttpHttpTransport(client: OkHttpClient): HttpTransport =
    CustomClientOkHttpTransport(OkHttpCalls(client))

/** Shares the runtime's pool and timeouts without replaying provider headers on redirects. */
@InternalAgentRuntimeApi
actual fun redirectSafeHttpTransport(): HttpTransport = okHttpHttpTransport(DefaultOkHttpTransport.redirectSafeClient)

private class CustomClientOkHttpTransport(
    val calls: OkHttpCalls,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        calls.streamFlow(request, strictSingleAttempt = false)

    override suspend fun execute(request: HttpRequest): HttpResponse =
        calls.execute(request, strictSingleAttempt = false)
}

private class StrictSingleAttemptOkHttpTransport(
    private val calls: OkHttpCalls,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        calls.streamFlow(request, strictSingleAttempt = true)

    override suspend fun execute(request: HttpRequest): HttpResponse =
        calls.execute(request, strictSingleAttempt = true)
}

private object DefaultOkHttpTransport : OkHttpCalls(
    OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .build(),
)

/** Calls through [client], each cancelled with the coroutine that made it. */
private open class OkHttpCalls(val client: OkHttpClient) {
    private val nonRetryClient: OkHttpClient = client.newBuilder()
        .retryOnConnectionFailure(false)
        .build()

    val redirectSafeClient: OkHttpClient by lazy {
        if (!client.followRedirects && !client.followSslRedirects) client
        else client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    private val strictSingleAttemptClient: OkHttpClient by lazy { buildStrictSingleAttemptClient(client) }

    suspend fun execute(request: HttpRequest, strictSingleAttempt: Boolean = false): HttpResponse = withContext(Dispatchers.IO) {
        cancellable(newCall(request, strictSingleAttempt)) { call ->
            call.execute().use { response ->
                HttpResponse(
                    statusCode = response.code,
                    headers = response.headers.toMultimap(),
                    body = response.body?.bytes() ?: ByteArray(0),
                )
            }
        }
    }

    suspend fun stream(
        request: HttpRequest,
        strictSingleAttempt: Boolean = false,
        onResponse: suspend (Int, Map<String, List<String>>) -> Unit,
        onData: suspend (ByteArray) -> Unit,
    ) = cancellable(newCall(request, strictSingleAttempt)) { call ->
        call.execute().use { response ->
            onResponse(response.code, response.headers.toMultimap())
            val source = response.body?.source() ?: return@use
            val buffer = Buffer()
            while (source.read(buffer, STREAM_CHUNK_SIZE) != -1L) {
                val bytes = buffer.readByteArray()
                if (bytes.isNotEmpty()) onData(bytes)
            }
        }
    }

    private fun newCall(request: HttpRequest, strictSingleAttempt: Boolean): Call {
        val strict = strictSingleAttempt || request.hasMcpProtocolHeaders()
        val effectiveClient = when {
            strict && request.retryable -> redirectSafeClient
            strict -> strictSingleAttemptClient
            request.retryable -> client
            else -> nonRetryClient
        }
        return effectiveClient.newCall(request.toOkHttpRequest())
    }
}

private sealed interface OkHttpStreamItem {
    data class Event(val event: HttpEvent) : OkHttpStreamItem
    data class Failure(val error: Throwable) : OkHttpStreamItem
}

private fun OkHttpCalls.streamFlow(request: HttpRequest, strictSingleAttempt: Boolean): Flow<HttpEvent> =
    flow<OkHttpStreamItem> {
        stream(
            request = request,
            strictSingleAttempt = strictSingleAttempt,
            onResponse = { statusCode, headers ->
                emit(OkHttpStreamItem.Event(HttpEvent.Response(statusCode, headers)))
            },
            onData = { bytes -> emit(OkHttpStreamItem.Event(HttpEvent.Data(bytes))) },
        )
        emit(OkHttpStreamItem.Event(HttpEvent.Done))
    }.catch { cause ->
        if (cause is CancellationException) throw cause
        currentCoroutineContext().ensureActive()
        emit(OkHttpStreamItem.Failure(cause))
    }.flowOn(Dispatchers.IO).transform { item ->
        when (item) {
            is OkHttpStreamItem.Event -> emit(item.event)
            is OkHttpStreamItem.Failure -> {
                currentCoroutineContext().ensureActive()
                throw item.error
            }
        }
    }

/**
 * Dedicated zero-idle pool + disabled redirects for strict single-attempt non-retryable exchanges
 * (such as MCP `tools/call`): isolated from [base]'s pool so stale/closed sockets left by prior
 * discovery calls or idle keep-alive closures are never reused, and `maxIdleConnections = 0`
 * synchronously evicts and closes the socket once the exchange finishes.
 */
private fun buildStrictSingleAttemptClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
    .connectionPool(ConnectionPool(0, 1L, TimeUnit.SECONDS))
    .retryOnConnectionFailure(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/**
 * Runs [block] on [call], cancelling the call when the caller is: a blocking OkHttp call does not see a coroutine
 * cancelled, so a timeout or a stopped run would otherwise wait for the server, up to the read timeout.
 */
private suspend fun <T> cancellable(call: Call, block: suspend (Call) -> T): T = coroutineScope {
    val watch = launch { try { awaitCancellation() } finally { call.cancel() } }
    try {
        block(call)
    } catch (failure: IOException) {
        // The call ended because the caller was cancelled: that, not the closed socket, is what happened.
        currentCoroutineContext().ensureActive()
        throw failure
    } finally {
        watch.cancel()
    }
}

private fun HttpRequest.toOkHttpRequest(): Request {
    val builder = Request.Builder().url(url)
    headers.forEach { (name, value) -> builder.addHeader(name, value) }
    val methodName = method.uppercase()
    val requestBody = when (methodName) {
        "GET", "HEAD" -> null
        else -> {
            val payload = body ?: ByteArray(0)
            if (retryable) payload.toRequestBody() else OneShotBytesRequestBody(payload)
        }
    }
    return builder.method(methodName, requestBody).build()
}

private class OneShotBytesRequestBody(
    private val bytes: ByteArray,
) : RequestBody() {
    override fun contentType(): MediaType? = null

    override fun contentLength(): Long = bytes.size.toLong()

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        sink.write(bytes)
    }
}

private const val STREAM_CHUNK_SIZE = 8192L

private const val CONNECT_TIMEOUT_MILLIS = 10_000L
private const val READ_TIMEOUT_MILLIS = 300_000L
private const val PING_INTERVAL_SECONDS = 30L
