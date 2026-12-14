package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.FoundException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import java.io.IOException

internal typealias ServerRoutes = CoreServerRoutes

internal fun mapAndroidFetchModelsError(failed: Throwable): JsonRpcException? {
    if (failed !is IOException) return null
    val found = generateSequence<Throwable>(failed) { it.cause }.filterIsInstance<FoundException>().firstOrNull()
    return JsonRpcException(JsonRpcErrorCodes.REJECTED, failed.message ?: "model list not loaded", found?.finding?.let(::findingData))
}
