package cc.noharry.agent.transport

import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.IOException
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.addValue
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.darwin.NSObject
import platform.posix.memcpy

/**
 * Apple `NSURLSession`-backed [HttpTransport] for iOS targets.
 *
 * [stream] delivers HTTP headers and response body chunks incrementally via
 * [NSURLSessionDataDelegateProtocol] into a [callbackFlow] without buffering the full body in memory,
 * cancelling the active [NSURLSessionDataTask] and invalidating its delegate session on cancellation.
 */
@OptIn(ExperimentalForeignApi::class)
class DarwinHttpTransport(
    val connectTimeoutMillis: Long = CONNECT_TIMEOUT_MILLIS,
    val readTimeoutMillis: Long = READ_TIMEOUT_MILLIS,
) : HttpTransport {
    private val session: NSURLSession
    private val effectiveRequestTimeoutMillis: Long

    override val supportsStreaming: Boolean = true

    init {
        require(connectTimeoutMillis > 0L && readTimeoutMillis > 0L) { "HTTP timeouts must be positive." }
        effectiveRequestTimeoutMillis = minOf(connectTimeoutMillis, readTimeoutMillis)
        val isDefault = connectTimeoutMillis == CONNECT_TIMEOUT_MILLIS && readTimeoutMillis == READ_TIMEOUT_MILLIS
        session = if (isDefault) defaultSession else createSession(effectiveRequestTimeoutMillis)
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> = callbackFlow {
        val urlRequest = request.toNSURLRequest(effectiveRequestTimeoutMillis)
        val delegateQueue = createDelegateQueue()
        val delegate = StreamingSessionDelegate(scope = this)
        val streamSession = createStreamingSession(effectiveRequestTimeoutMillis, delegate, delegateQueue)
        val task = streamSession.dataTaskWithRequest(urlRequest)
        task.resume()
        awaitClose {
            delegate.markCancelled()
            task.cancel()
            streamSession.invalidateAndCancel()
            delegateQueue.cancelAllOperations()
        }
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val urlRequest = request.toNSURLRequest(effectiveRequestTimeoutMillis)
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
        private val defaultSession: NSURLSession =
            createSession(minOf(CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS))

        private fun createSession(requestTimeoutMillis: Long): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.timeoutIntervalForRequest = requestTimeoutMillis.toDouble() / MILLIS_PER_SECOND
            return NSURLSession.sessionWithConfiguration(config)
        }

        private fun createStreamingSession(
            requestTimeoutMillis: Long,
            delegate: NSURLSessionDataDelegateProtocol,
            delegateQueue: NSOperationQueue,
        ): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.timeoutIntervalForRequest = requestTimeoutMillis.toDouble() / MILLIS_PER_SECOND
            config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            config.URLCache = null
            return NSURLSession.sessionWithConfiguration(
                configuration = config,
                delegate = delegate,
                delegateQueue = delegateQueue,
            )
        }

        private fun createDelegateQueue(): NSOperationQueue = NSOperationQueue().apply {
            maxConcurrentOperationCount = 1
            name = "cc.noharry.agent.transport.DarwinHttpStream"
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private class StreamingSessionDelegate(
    private val scope: ProducerScope<HttpEvent>,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val stateLock = PlatformReentrantLock()
    private var cancelled = false
    private var responseEmitted = false

    fun markCancelled() {
        stateLock.withLock { cancelled = true }
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        if (isCancelled()) {
            completionHandler(NSURLSessionResponseCancel)
            return
        }
        val httpResponse = didReceiveResponse as? NSHTTPURLResponse
        if (httpResponse == null) {
            completionHandler(NSURLSessionResponseCancel)
            scope.close(IOException("Expected NSHTTPURLResponse."))
            return
        }
        val sent = scope.trySendBlocking(
            HttpEvent.Response(
                statusCode = httpResponse.statusCode.toInt(),
                headers = httpResponse.toHeaderMap(),
            ),
        )
        if (sent.isFailure) {
            markCancelled()
            completionHandler(NSURLSessionResponseCancel)
            return
        }
        stateLock.withLock { responseEmitted = true }
        completionHandler(NSURLSessionResponseAllow)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (isCancelled()) {
            dataTask.cancel()
            return
        }
        val chunk = didReceiveData.toByteArray()
        if (chunk.isEmpty()) return
        val sent = scope.trySendBlocking(HttpEvent.Data(chunk))
        if (sent.isFailure) {
            markCancelled()
            dataTask.cancel()
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        session.finishTasksAndInvalidate()
        if (isCancelled()) {
            scope.close()
            return
        }
        if (didCompleteWithError != null) {
            scope.close(IOException(didCompleteWithError.localizedDescription))
            return
        }
        val emitted = stateLock.withLock { responseEmitted }
        if (!emitted) {
            scope.close(IOException("HTTP stream completed without response."))
            return
        }
        scope.trySendBlocking(HttpEvent.Done)
        scope.close()
    }

    private fun isCancelled(): Boolean = stateLock.withLock { cancelled }
}

@OptIn(ExperimentalForeignApi::class)
internal fun HttpRequest.toNSURLRequest(timeoutMillis: Long = CONNECT_TIMEOUT_MILLIS): NSMutableURLRequest {
    val nsUrl = NSURL.URLWithString(url) ?: throw IllegalArgumentException("Invalid URL: $url")
    val urlRequest = NSMutableURLRequest(uRL = nsUrl)
    val methodName = method.uppercase()
    urlRequest.setHTTPMethod(methodName)
    urlRequest.setTimeoutInterval(timeoutMillis.toDouble() / MILLIS_PER_SECOND)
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
