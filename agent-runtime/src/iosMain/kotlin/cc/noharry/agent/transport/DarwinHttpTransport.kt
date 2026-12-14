package cc.noharry.agent.transport

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.IOException
import platform.Foundation.NSData
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.addValue
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.posix.memcpy

/**
 * Apple `NSURLSession`-backed [HttpTransport] foundation for iOS targets.
 *
 * Mirrors [HttpTransport] cancellation and timeout semantics; incremental SSE delegate streaming
 * can be layered on top without changing the public contract.
 */
@OptIn(ExperimentalForeignApi::class)
class DarwinHttpTransport(
    val connectTimeoutMillis: Long = CONNECT_TIMEOUT_MILLIS,
    val readTimeoutMillis: Long = READ_TIMEOUT_MILLIS,
) : HttpTransport {
    private val session: NSURLSession

    init {
        require(connectTimeoutMillis > 0L && readTimeoutMillis > 0L) { "HTTP timeouts must be positive." }
        val isDefault = connectTimeoutMillis == CONNECT_TIMEOUT_MILLIS && readTimeoutMillis == READ_TIMEOUT_MILLIS
        session = if (isDefault) defaultSession else createSession(readTimeoutMillis)
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        val response = execute(request)
        emit(HttpEvent.Response(response.statusCode, response.headers))
        if (response.body.isNotEmpty()) {
            emit(HttpEvent.Data(response.body))
        }
        emit(HttpEvent.Done)
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val urlRequest = request.toNSURLRequest()
        return suspendCancellableCoroutine { continuation ->
            val task = session.dataTaskWithRequest(urlRequest) { data, response, error ->
                if (!continuation.isActive) return@dataTaskWithRequest
                if (error != null) {
                    continuation.resumeWithException(IOException(error.localizedDescription))
                    return@dataTaskWithRequest
                }
                val httpResponse = response as? NSHTTPURLResponse
                if (httpResponse == null) {
                    continuation.resumeWithException(IOException("Expected NSHTTPURLResponse."))
                    return@dataTaskWithRequest
                }
                continuation.resume(
                    HttpResponse(
                        statusCode = httpResponse.statusCode.toInt(),
                        headers = httpResponse.toHeaderMap(),
                        body = data?.toByteArray() ?: ByteArray(0),
                    ),
                )
            }
            continuation.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    private companion object {
        private val defaultSession: NSURLSession = createSession(READ_TIMEOUT_MILLIS)

        private fun createSession(readTimeoutMillis: Long): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.timeoutIntervalForRequest = readTimeoutMillis.toDouble() / MILLIS_PER_SECOND
            return NSURLSession.sessionWithConfiguration(config)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun HttpRequest.toNSURLRequest(): NSMutableURLRequest {
    val nsUrl = NSURL.URLWithString(url) ?: throw IllegalArgumentException("Invalid URL: $url")
    val urlRequest = NSMutableURLRequest(uRL = nsUrl)
    val methodName = method.uppercase()
    urlRequest.setHTTPMethod(methodName)
    headers.forEach { (name, value) ->
        urlRequest.addValue(value, forHTTPHeaderField = name)
    }
    if (methodName != "GET" && methodName != "HEAD") {
        urlRequest.setHTTPBody((body ?: ByteArray(0)).toNSData())
    }
    return urlRequest
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.convert())
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytes, length)
    }
    return out
}

private fun NSHTTPURLResponse.toHeaderMap(): Map<String, List<String>> =
    allHeaderFields.entries.associate { (key, value) ->
        key.toString() to listOf(value.toString())
    }

private const val CONNECT_TIMEOUT_MILLIS = 10_000L
private const val READ_TIMEOUT_MILLIS = 300_000L
private const val MILLIS_PER_SECOND = 1_000.0
