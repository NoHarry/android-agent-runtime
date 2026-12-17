package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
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
import platform.Foundation.NSLock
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

internal fun defaultModelRedirectSafeTransport(): HttpTransport = ModelDarwinHttpTransport

/**
 * Redirect-safe `NSURLSession`-backed [HttpTransport] owned by `:agent-models` for iOS targets.
 * Uses [NSLock] directly with zero custom cinterops and refuses all HTTP redirects so provider
 * credentials are never replayed to another host.
 */
@OptIn(ExperimentalForeignApi::class)
private object ModelDarwinHttpTransport : HttpTransport {
    override val supportsStreaming: Boolean = true

    override fun stream(request: HttpRequest): Flow<HttpEvent> = callbackFlow {
        val urlRequest = request.toNSURLRequest(READ_TIMEOUT_MILLIS)
        val delegateQueue = NSOperationQueue().apply {
            maxConcurrentOperationCount = 1
            name = "cc.noharry.agent.models.DarwinHttpStream"
        }
        val delegate = ModelStreamingSessionDelegate(scope = this)
        val session = createStreamingSession(READ_TIMEOUT_MILLIS, delegate, delegateQueue)
        val task = session.dataTaskWithRequest(urlRequest)
        val connectWatcher = launch {
            delay(CONNECT_TIMEOUT_MILLIS)
            if (delegate.tryTriggerConnectTimeout(CONNECT_TIMEOUT_MILLIS)) {
                task.cancel()
                session.invalidateAndCancel()
            }
        }
        delegate.attachConnectWatcher(connectWatcher)
        task.resume()
        awaitClose {
            connectWatcher.cancel()
            delegate.markCancelled()
            task.cancel()
            session.invalidateAndCancel()
            delegateQueue.cancelAllOperations()
        }
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        var statusCode = -1
        var responseHeaders: Map<String, List<String>> = emptyMap()
        val buffer = Buffer()
        var sawResponse = false
        stream(request).collect { event ->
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
        return HttpResponse(statusCode, responseHeaders, buffer.readByteArray())
    }

    private fun createStreamingSession(
        readTimeoutMillis: Long,
        delegate: NSURLSessionDataDelegateProtocol,
        delegateQueue: NSOperationQueue,
    ): NSURLSession {
        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
        config.timeoutIntervalForRequest = readTimeoutMillis.toDouble() / MILLIS_PER_SECOND
        config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
        config.URLCache = null
        return NSURLSession.sessionWithConfiguration(config, delegate, delegateQueue)
    }
}

@OptIn(ExperimentalForeignApi::class)
private class ModelStreamingSessionDelegate(
    private val scope: ProducerScope<HttpEvent>,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val lock = NSLock()
    private var cancelled = false
    private var headersReceived = false
    private var responseEmitted = false
    private var connectWatcher: Job? = null

    fun attachConnectWatcher(watcher: Job) {
        val shouldCancel = withNsLock {
            connectWatcher = watcher
            headersReceived || cancelled
        }
        if (shouldCancel) watcher.cancel()
    }

    fun tryTriggerConnectTimeout(connectTimeoutMillis: Long): Boolean {
        val won = withNsLock {
            if (headersReceived || cancelled) {
                false
            } else {
                headersReceived = true
                cancelled = true
                true
            }
        }
        if (won) scope.close(IOException("HTTP connect/response-header timeout after ${connectTimeoutMillis}ms"))
        return won
    }

    fun markCancelled() {
        val watcher = withNsLock {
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
        completionHandler(null)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        val (accepted, watcher) = withNsLock {
            if (cancelled || headersReceived) false to connectWatcher
            else {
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
            HttpEvent.Response(httpResponse.statusCode.toInt(), httpResponse.toHeaderMap()),
        )
        if (sent.isFailure) {
            markCancelled()
            completionHandler(NSURLSessionResponseCancel)
            return
        }
        withNsLock { responseEmitted = true }
        completionHandler(NSURLSessionResponseAllow)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        if (isCancelled()) {
            dataTask.cancel()
            return
        }
        val chunk = didReceiveData.toByteArray()
        if (chunk.isEmpty()) return
        if (scope.trySendBlocking(HttpEvent.Data(chunk)).isFailure) {
            markCancelled()
            dataTask.cancel()
        }
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        val watcher = withNsLock { headersReceived = true; connectWatcher }
        watcher?.cancel()
        session.finishTasksAndInvalidate()
        if (isCancelled()) {
            scope.close()
            return
        }
        if (didCompleteWithError != null) {
            scope.close(IOException(didCompleteWithError.localizedDescription))
            return
        }
        if (!withNsLock { responseEmitted }) {
            scope.close(IOException("HTTP stream completed without response."))
            return
        }
        scope.trySendBlocking(HttpEvent.Done)
        scope.close()
    }

    private fun isCancelled(): Boolean = withNsLock { cancelled }

    private inline fun <T> withNsLock(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun HttpRequest.toNSURLRequest(timeoutMillis: Long): NSMutableURLRequest {
    val nsUrl = NSURL.URLWithString(url) ?: throw IllegalArgumentException("Invalid URL: $url")
    val urlRequest = NSMutableURLRequest(uRL = nsUrl)
    val methodName = method.uppercase()
    urlRequest.setHTTPMethod(methodName)
    urlRequest.setTimeoutInterval(timeoutMillis.toDouble() / MILLIS_PER_SECOND)
    headers.forEach { (name, value) -> urlRequest.addValue(value, forHTTPHeaderField = name) }
    if (methodName != "GET" && methodName != "HEAD") {
        urlRequest.setHTTPBody((body ?: ByteArray(0)).toNSData())
    }
    return urlRequest
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned -> NSData.dataWithBytes(pinned.addressOf(0), size.convert()) }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return out
}

private fun NSHTTPURLResponse.toHeaderMap(): Map<String, List<String>> =
    allHeaderFields.entries.associate { (key, value) -> key.toString() to listOf(value.toString()) }

private const val CONNECT_TIMEOUT_MILLIS = 10_000L
private const val READ_TIMEOUT_MILLIS = 300_000L
private const val MILLIS_PER_SECOND = 1_000.0
