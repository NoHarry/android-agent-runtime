package cc.noharry.agent.mcp

import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class RecordingStreamTransport(
    private val streamHandler: (HttpRequest) -> Flow<HttpEvent>,
) : HttpTransport {
    override val supportsStreaming: Boolean = true

    private val lock = KitReentrantLock()
    private val recorded = mutableListOf<HttpRequest>()

    val requests: List<HttpRequest>
        get() = lock.withLock { recorded.toList() }

    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        lock.withLock { recorded += request }
        streamHandler(request).collect { emit(it) }
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        lock.withLock { recorded += request }
        error("execute() should not be called when stream() emits HttpEvent.Response")
    }
}

internal fun jsonEvents(
    body: String,
    statusCode: Int = 200,
    headers: Map<String, String> = emptyMap(),
): Flow<HttpEvent> = flow {
    val map = buildMap {
        headers.forEach { (k, v) -> put(k, listOf(v)) }
        put("Content-Type", listOf("application/json"))
    }
    emit(HttpEvent.Response(statusCode, map))
    if (body.isNotEmpty()) emit(HttpEvent.Data(body.encodeToByteArray()))
    emit(HttpEvent.Done)
}

internal fun statusEvents(
    statusCode: Int,
    body: String = "",
    headers: Map<String, String> = emptyMap(),
): Flow<HttpEvent> = flow {
    val map = headers.mapValues { listOf(it.value) }
    emit(HttpEvent.Response(statusCode, map))
    if (body.isNotEmpty()) emit(HttpEvent.Data(body.encodeToByteArray()))
    emit(HttpEvent.Done)
}

internal fun sseChunkEvents(
    chunks: List<ByteArray>,
    statusCode: Int = 200,
    headers: Map<String, String> = emptyMap(),
): Flow<HttpEvent> = flow {
    val map = buildMap {
        headers.forEach { (k, v) -> put(k, listOf(v)) }
        put("Content-Type", listOf("text/event-stream"))
    }
    emit(HttpEvent.Response(statusCode, map))
    chunks.forEach { emit(HttpEvent.Data(it)) }
    emit(HttpEvent.Done)
}

internal fun HttpRequest.jsonBody(): JsonObject =
    Json.parseToJsonElement((body ?: ByteArray(0)).decodeToString()).jsonObject

internal fun HttpRequest.rpcMethod(): String =
    jsonBody()["method"]!!.jsonPrimitive.content

internal fun HttpRequest.rpcId(): Int? =
    jsonBody()["id"]?.jsonPrimitive?.intOrNull
