package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink

internal fun defaultModelRedirectSafeTransport(): HttpTransport = ModelOkHttpTransport

/** Redirect-safe OkHttp [HttpTransport] owned by `:agent-models` for JVM and Android targets. */
private object ModelOkHttpTransport : HttpTransport {
    override val supportsStreaming: Boolean = true

    private val retryableClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val nonRetryClient: OkHttpClient = retryableClient.newBuilder()
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun execute(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        cancellable(newCall(request)) { call ->
            call.execute().use { response ->
                HttpResponse(
                    statusCode = response.code,
                    headers = response.headers.toMultimap(),
                    body = response.body?.bytes() ?: ByteArray(0),
                )
            }
        }
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        flow<ModelStreamItem> {
            cancellable(newCall(request)) { call ->
                call.execute().use { response ->
                    emit(ModelStreamItem.Event(HttpEvent.Response(response.code, response.headers.toMultimap())))
                    val source = response.body?.source() ?: return@use
                    val buffer = Buffer()
                    while (source.read(buffer, STREAM_CHUNK_SIZE) != -1L) {
                        val bytes = buffer.readByteArray()
                        if (bytes.isNotEmpty()) emit(ModelStreamItem.Event(HttpEvent.Data(bytes)))
                    }
                }
            }
            emit(ModelStreamItem.Event(HttpEvent.Done))
        }.catch { cause ->
            if (cause is CancellationException) throw cause
            currentCoroutineContext().ensureActive()
            emit(ModelStreamItem.Failure(cause))
        }.flowOn(Dispatchers.IO).transform { item ->
            when (item) {
                is ModelStreamItem.Event -> emit(item.event)
                is ModelStreamItem.Failure -> {
                    currentCoroutineContext().ensureActive()
                    throw item.error
                }
            }
        }

    private fun newCall(request: HttpRequest): Call {
        val client = if (request.retryable) retryableClient else nonRetryClient
        return client.newCall(request.toOkHttpRequest())
    }
}

private sealed interface ModelStreamItem {
    data class Event(val event: HttpEvent) : ModelStreamItem
    data class Failure(val error: Throwable) : ModelStreamItem
}

private suspend fun <T> cancellable(call: Call, block: suspend (Call) -> T): T = coroutineScope {
    val watch = launch { try { awaitCancellation() } finally { call.cancel() } }
    try {
        block(call)
    } catch (failure: IOException) {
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
            if (retryable) payload.toRequestBody() else ModelOneShotBytesRequestBody(payload)
        }
    }
    return builder.method(methodName, requestBody).build()
}

private class ModelOneShotBytesRequestBody(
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
