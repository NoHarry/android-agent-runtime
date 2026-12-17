package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal class ModelTestTransport(
    private val body: ByteArray,
    override val supportsStreaming: Boolean = true,
    private val chunkSize: Int = 17,
    private val done: Boolean = true,
    private val status: Int = 200,
) : HttpTransport {
    val captured = mutableListOf<HttpRequest>()

    override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
        check(supportsStreaming)
        captured += request
        emit(HttpEvent.Response(status))
        for (start in body.indices step chunkSize) {
            emit(HttpEvent.Data(body.copyOfRange(start, minOf(start + chunkSize, body.size))))
        }
        if (done) emit(HttpEvent.Done)
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        captured += request
        return HttpResponse(status, body = body)
    }
}
