package cc.noharry.agent.transport

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import okio.Buffer
import okio.IOException
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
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
 * All requests issued through [forStrictSingleAttempt] (or carrying MCP protocol headers)
 * refuse HTTP redirects so non-idempotent bodies are never replayed.
 */
@OptIn(ExperimentalForeignApi::class)
class DarwinHttpTransport(
    val connectTimeoutMillis: Long = CONNECT_TIMEOUT_MILLIS,
    val readTimeoutMillis: Long = READ_TIMEOUT_MILLIS,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    init {
        require(connectTimeoutMillis > 0L && readTimeoutMillis > 0L) { "HTTP timeouts must be positive." }
    }

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        streamRequest(request, strictSingleAttempt = false)

    override suspend fun execute(request: HttpRequest): HttpResponse =
        executeRequest(request, strictSingleAttempt = false)

    internal fun strictSingleAttemptView(): HttpTransport = StrictSingleAttemptDarwinHttpTransport(this)

    private fun streamRequest(request: HttpRequest, strictSingleAttempt: Boolean): Flow<HttpEvent> = callbackFlow {
        val urlRequest = request.toNSURLRequest(readTimeoutMillis)
        val delegateQueue = createDelegateQueue()
        val delegate = StreamingSessionDelegate(
            scope = this,
            disableRedirects = shouldDisableDarwinRedirects(request, strictSingleAttempt),
        )
        val streamSession = createStreamingSession(readTimeoutMillis, delegate, delegateQueue)
        val task = streamSession.dataTaskWithRequest(urlRequest)
        val connectWatcher = launch {
            delay(connectTimeoutMillis)
            if (delegate.tryTriggerConnectTimeout(connectTimeoutMillis)) {
                task.cancel()
                streamSession.invalidateAndCancel()
            }
        }
        delegate.attachConnectWatcher(connectWatcher)
        task.resume()
        awaitClose {
            connectWatcher.cancel()
            delegate.markCancelled()
            task.cancel()
            streamSession.invalidateAndCancel()
            delegateQueue.cancelAllOperations()
        }
    }

    private suspend fun executeRequest(request: HttpRequest, strictSingleAttempt: Boolean): HttpResponse {
        var statusCode = -1
        var responseHeaders: Map<String, List<String>> = emptyMap()
        val buffer = Buffer()
        var sawResponse = false
        streamRequest(request, strictSingleAttempt).collect { event ->
            when (event) {
                is HttpEvent.Response -> {
                    sawResponse = true
                    statusCode = event.statusCode
                    responseHeaders = event.headers
                }
                is HttpEvent.Data -> buffer.write(event.bytes)
                HttpEvent.Done -> Unit
            }
        }
        if (!sawResponse) throw IOException("Expected NSHTTPURLResponse.")
        return HttpResponse(
            statusCode = statusCode,
            headers = responseHeaders,
            body = buffer.readByteArray(),
        )
    }

    private class StrictSingleAttemptDarwinHttpTransport(
        private val delegate: DarwinHttpTransport,
    ) : HttpTransport {
        override val supportsStreaming: Boolean = delegate.supportsStreaming

        override fun stream(request: HttpRequest): Flow<HttpEvent> =
            delegate.streamRequest(request, strictSingleAttempt = true)

        override suspend fun execute(request: HttpRequest): HttpResponse =
            delegate.executeRequest(request, strictSingleAttempt = true)
    }

    private companion object {
        private fun createStreamingSession(
            readTimeoutMillis: Long,
            delegate: NSURLSessionDataDelegateProtocol,
            delegateQueue: NSOperationQueue,
        ): NSURLSession {
            val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
            config.timeoutIntervalForRequest = readTimeoutMillis.toDouble() / MILLIS_PER_SECOND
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

internal actual fun HttpTransport.forStrictSingleAttempt(): HttpTransport =
    if (this is DarwinHttpTransport) strictSingleAttemptView() else this

/** The session delegate rejects redirects for all methods and schemes. */
@InternalAgentRuntimeApi
actual fun redirectSafeHttpTransport(): HttpTransport = DarwinHttpTransport().strictSingleAttemptView()

internal fun shouldDisableDarwinRedirects(
    request: HttpRequest,
    strictSingleAttempt: Boolean,
): Boolean = strictSingleAttempt || request.hasMcpProtocolHeaders()

@OptIn(ExperimentalForeignApi::class)
private class StreamingSessionDelegate(
    private val scope: ProducerScope<HttpEvent>,
    private val disableRedirects: Boolean = false,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val stateLock = KitReentrantLock()
    private var cancelled = false
    private var headersReceived = false
    private var responseEmitted = false
    private var connectWatcher: Job? = null

    fun attachConnectWatcher(watcher: Job) {
        val shouldCancel = stateLock.withLock {
            connectWatcher = watcher
            headersReceived || cancelled
        }
        if (shouldCancel) watcher.cancel()
    }

    fun tryTriggerConnectTimeout(connectTimeoutMillis: Long): Boolean {
        val won = stateLock.withLock {
            if (headersReceived || cancelled) {
                false
            } else {
                headersReceived = true
                cancelled = true
                true
            }
        }
        if (won) {
            scope.close(IOException("HTTP connect/response-header timeout after ${connectTimeoutMillis}ms"))
        }
        return won
    }

    fun markCancelled() {
        val watcher = stateLock.withLock {
            cancelled = true
            headersReceived = true
            connectWatcher
        }
        watcher?.cancel()
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        if (disableRedirects || isCancelled()) {
            completionHandler(null)
        } else {
            completionHandler(newRequest)
        }
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        val (accepted, watcher) = stateLock.withLock {
            if (cancelled || headersReceived) {
                false to connectWatcher
            } else {
                headersReceived = true
                true to connectWatcher
            }
        }
        watcher?.cancel()
        if (!accepted) {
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
        disarmConnectWatcher()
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

    private fun disarmConnectWatcher() {
        val watcher = stateLock.withLock {
            headersReceived = true
            connectWatcher
        }
        watcher?.cancel()
    }

    private fun isCancelled(): Boolean = stateLock.withLock { cancelled }
}

@OptIn(ExperimentalForeignApi::class)
internal fun HttpRequest.toNSURLRequest(timeoutMillis: Long = READ_TIMEOUT_MILLIS): NSMutableURLRequest {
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
