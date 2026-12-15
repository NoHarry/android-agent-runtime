package cc.noharry.agent.appserver.protocol.jsonrpc

import cc.noharry.agent.appserver.protocol.AtomicMap
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** A request either side can send: its method name and how its params and result look on the wire. */
class RequestMethod<P, R>(val name: String, val params: KSerializer<P>, val result: KSerializer<R>)

/** A notification: its method name and how its params look on the wire. */
class NotificationMethod<P>(val name: String, val params: KSerializer<P>)

/**
 * One end of a connection, the same on the server and the client: sends requests and waits for their answers, sends
 * notifications, and hands what arrives to [onRequest] and [onNotification]. Notifications are handled one at a time
 * in the order they came, so state built from them stays consistent; each incoming request starts in arrival order
 * and then runs on its own, so one that takes long (or waits for a person, like an approval) holds up nothing else.
 */
@OptIn(ExperimentalAtomicApi::class)
class JsonRpcPeer(
    private val channel: MessageChannel,
    private val scope: CoroutineScope,
    private val onRequest: suspend (JsonRpcRequest) -> JsonElement?,
    private val onNotification: suspend (JsonRpcNotification) -> Unit,
    private val onClosed: () -> Unit = {},
    /** A notification handler that threw, or an answer that could not be sent; the connection goes on. */
    private val onError: (Throwable) -> Unit = {},
) {
    private val nextId = AtomicLong(1L)
    private val pending = AtomicMap<String, CompletableDeferred<JsonElement>>()
    private var loop: Job? = null

    fun start(): Job = scope.launch {
        try {
            for (message in channel.incoming) handle(message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (closed: ClosedReceiveChannelException) {
            onError(closed)
        } catch (failed: Throwable) {
            if (failed.isFatal()) throw failed
            onError(failed)
        } finally {
            failPending()
            onClosed()
        }
    }.also { loop = it }

    internal fun pendingRequestCountForTest(): Int = pending.size

    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R {
        val id = JsonPrimitive(nextId.fetchAndAdd(1L))
        val key = id.idKey()
        val answer = CompletableDeferred<JsonElement>()
        pending[key] = answer
        try {
            send(JsonRpcRequest(id, method.name, ProtocolJson.encodeToJsonElement(method.params, params)))
            val result = awaitAnswer(key, answer)
            return try {
                ProtocolJson.decodeFromJsonElement(method.result, result)
            } catch (unreadable: IllegalArgumentException) {
                // An answer that is not what [method] returns is refused like an error, which every caller handles.
                throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "unreadable answer to ${method.name}: ${unreadable.message}")
            }
        } finally {
            pending.remove(key)
            if (!answer.isCompleted) answer.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitAnswer(key: String, answer: CompletableDeferred<JsonElement>): JsonElement =
        suspendCancellableCoroutine { cont ->
            val settled = AtomicBoolean(false)
            cont.invokeOnCancellation {
                settled.store(true)
                pending.remove(key)
                answer.cancel()
            }
            answer.invokeOnCompletion { cause ->
                if (!settled.compareAndSet(expectedValue = false, newValue = true)) return@invokeOnCompletion
                if (cause != null) {
                    cont.resumeWithException(cause)
                } else {
                    cont.resume(answer.getCompleted())
                }
            }
        }

    suspend fun <P> notify(method: NotificationMethod<P>, params: P) {
        send(JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params)))
    }

    fun close() {
        channel.close()
        loop?.cancel()
        failPending()
    }

    private suspend fun handle(message: JsonRpcMessage) {
        when (message) {
            is JsonRpcNotification -> runCatchingHandler { onNotification(message) }
            // Undispatched: each request runs up to its first suspension in arrival order, so a handler that hands
            // its work to one thread (the server's main) queues it in the order the requests came.
            is JsonRpcRequest -> scope.launch(start = CoroutineStart.UNDISPATCHED) { answer(message) }
            is JsonRpcResponse -> {
                val waiting = pending[message.id.idKey()] ?: return
                val error = message.error
                if (error != null) {
                    waiting.completeExceptionally(JsonRpcException(error.code, error.message, error.data))
                } else {
                    waiting.complete(message.result ?: JsonNull)
                }
            }
        }
    }

    private suspend fun answer(request: JsonRpcRequest) {
        val response = try {
            JsonRpcResponse(request.id, result = onRequest(request) ?: JsonNull)
        } catch (error: CancellationException) {
            throw error
        } catch (error: JsonRpcException) {
            JsonRpcResponse(request.id, error = error.toError())
        } catch (error: SerializationException) {
            JsonRpcResponse(request.id, error = JsonRpcError(JsonRpcErrorCodes.INVALID_PARAMS, error.message.orEmpty()))
        } catch (error: IllegalArgumentException) {
            JsonRpcResponse(request.id, error = JsonRpcError(JsonRpcErrorCodes.INVALID_PARAMS, error.message.orEmpty()))
        } catch (error: Throwable) {
            // Whatever else a handler throws is answered, an Error too, so neither the connection nor the process ends
            // for one request; only a fatal one (out of memory, a broken class) goes on up.
            if (error.isFatal()) throw error
            JsonRpcResponse(request.id, error = JsonRpcError(JsonRpcErrorCodes.INTERNAL_ERROR, error.toString()))
        }
        runCatchingSend { send(response) }
    }

    private suspend fun send(message: JsonRpcMessage) {
        try {
            channel.send(message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ClosedSendChannelException) {
            throw JsonRpcException(JsonRpcErrorCodes.CONNECTION_CLOSED, "connection closed")
        } catch (error: Throwable) {
            if (channel is BoundedMessageChannel && channel.isClosed) {
                throw JsonRpcException(JsonRpcErrorCodes.CONNECTION_CLOSED, error.message ?: "connection closed")
            }
            throw error
        }
    }

    private suspend fun runCatchingHandler(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // A notification has no one to answer; one the handler cannot take must not end the connection.
            if (error.isFatal()) throw error
            onError(error)
        }
    }

    private suspend fun runCatchingSend(block: suspend () -> Unit) {
        try {
            block()
        } catch (gone: JsonRpcException) {
            // The asker is gone; there is no one to answer.
            onError(gone)
        }
    }

    private fun failPending() {
        val closed = JsonRpcException(JsonRpcErrorCodes.CONNECTION_CLOSED, "connection closed")
        pending.drain().values.forEach { it.completeExceptionally(closed) }
    }
}

/** Decodes a request's params as [method] describes them; a request without params reads as `{}`. */
fun <P, R> JsonRpcRequest.paramsOf(method: RequestMethod<P, R>): P =
    ProtocolJson.decodeFromJsonElement(method.params, params ?: kotlinx.serialization.json.JsonObject(emptyMap()))

/** Encodes [result] as [method]'s answer. */
fun <P, R> resultOf(method: RequestMethod<P, R>, result: R): JsonElement = ProtocolJson.encodeToJsonElement(method.result, result)

/** Decodes a notification's params as [method] describes them. */
fun <P> JsonRpcNotification.paramsOf(method: NotificationMethod<P>): P =
    ProtocolJson.decodeFromJsonElement(method.params, params ?: kotlinx.serialization.json.JsonObject(emptyMap()))
