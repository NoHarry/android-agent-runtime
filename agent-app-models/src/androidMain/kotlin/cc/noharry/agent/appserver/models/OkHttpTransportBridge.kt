package cc.noharry.agent.appserver.models

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Adapts an Android caller-supplied [OkHttpClient] (e.g. host trust store or test interceptor) to KMP [HttpTransport]. */
internal fun okHttpClientTransport(client: OkHttpClient): HttpTransport = object : HttpTransport {
    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        val response = execute(request)
        emit(HttpEvent.Response(response.statusCode, response.headers))
        if (response.body.isNotEmpty()) emit(HttpEvent.Data(response.body))
        emit(HttpEvent.Done)
    }

    override suspend fun execute(request: HttpRequest): HttpResponse =
        client.newCall(request.toOkHttpRequest()).awaitHttpResponse()
}

private fun HttpRequest.toOkHttpRequest(): Request {
    val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value?.toMediaTypeOrNull()
    val requestBody = body?.toRequestBody(contentType)
    val builder = Request.Builder().url(url).method(method, requestBody)
    headers.forEach { (name, value) -> builder.header(name, value) }
    return builder.build()
}

private suspend fun Call.awaitHttpResponse(): HttpResponse = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use {
                    HttpResponse(
                        statusCode = it.code,
                        headers = it.headers.toMultimap(),
                        body = it.body?.bytes() ?: ByteArray(0),
                    )
                }
            }
            if (continuation.isActive) result.fold(continuation::resume, continuation::resumeWithException)
        }
    })
}
