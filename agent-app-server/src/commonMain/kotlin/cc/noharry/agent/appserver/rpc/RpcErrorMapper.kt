package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.store.file.platform.StorageDiskFullException
import cc.noharry.agent.store.file.platform.StorageIoException
import cc.noharry.agent.store.file.platform.StorageProtectedUnavailableException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Deterministic JSON-RPC error mapper preserving structured error codes for BC-6 and BC-7. */
internal object RpcErrorMapper {
    const val CODE_NOT_INITIALIZED: String = "NOT_INITIALIZED"
    const val CODE_INVALID_PARAMS: String = "INVALID_PARAMS"
    const val CODE_METHOD_NOT_FOUND: String = "METHOD_NOT_FOUND"
    const val CODE_SESSION_NOT_FOUND: String = "SESSION_NOT_FOUND"
    const val CODE_PERMISSION_DENIED: String = "PERMISSION_DENIED"
    const val CODE_INCOMPATIBLE_SANDBOX_MODE: String = "INCOMPATIBLE_SANDBOX_MODE"
    const val CODE_INTERACTION_UNAVAILABLE: String = "INTERACTION_UNAVAILABLE"
    const val CODE_ENDPOINT_CHANGED: String = "ENDPOINT_CHANGED"
    const val CODE_STORAGE_FULL: String = "STORAGE_FULL"
    const val CODE_STORAGE_UNAVAILABLE: String = "STORAGE_UNAVAILABLE"
    const val CODE_STORAGE_IO: String = "STORAGE_IO"
    const val CODE_CONFLICT: String = "CONFLICT"
    const val CODE_INTERNAL: String = "INTERNAL_ERROR"

    fun structured(
        rpcCode: Int,
        errorCode: String,
        message: String,
        details: Map<String, String> = emptyMap(),
    ): JsonRpcException = JsonRpcException(
        code = rpcCode,
        message = message,
        data = buildErrorData(errorCode, details),
    )

    fun notInitialized(method: String): JsonRpcException = structured(
        rpcCode = JsonRpcErrorCodes.NOT_INITIALIZED,
        errorCode = CODE_NOT_INITIALIZED,
        message = "Connection must complete 'initialize' before calling '$method'.",
        details = mapOf("method" to method),
    )

    fun invalidParams(message: String, field: String? = null): JsonRpcException = structured(
        rpcCode = JsonRpcErrorCodes.INVALID_PARAMS,
        errorCode = CODE_INVALID_PARAMS,
        message = message,
        details = field?.let { mapOf("field" to it) }.orEmpty(),
    )

    fun methodNotFound(method: String): JsonRpcException = structured(
        rpcCode = JsonRpcErrorCodes.METHOD_NOT_FOUND,
        errorCode = CODE_METHOD_NOT_FOUND,
        message = "Unknown RPC method '$method'.",
        details = mapOf("method" to method),
    )

    fun rejected(errorCode: String, message: String, details: Map<String, String> = emptyMap()): JsonRpcException =
        structured(JsonRpcErrorCodes.REJECTED, errorCode, message, details)

    fun mapThrowable(error: Throwable): JsonRpcException = when (error) {
        is JsonRpcException -> error
        is SerializationException -> invalidParams(error.message ?: "Invalid JSON-RPC parameters.")
        is IllegalArgumentException -> invalidParams(error.message ?: "Invalid parameter value.")
        is StorageDiskFullException -> structured(
            JsonRpcErrorCodes.STORAGE_FAILED,
            CODE_STORAGE_FULL,
            error.message ?: "Storage device is full.",
        )
        is StorageProtectedUnavailableException -> structured(
            JsonRpcErrorCodes.STORAGE_FAILED,
            CODE_STORAGE_UNAVAILABLE,
            error.message ?: "Protected storage is temporarily unavailable.",
        )
        is StorageIoException -> structured(
            JsonRpcErrorCodes.STORAGE_FAILED,
            CODE_STORAGE_IO,
            error.message ?: "Storage I/O error.",
        )
        is IllegalStateException -> rejected(CODE_CONFLICT, error.message ?: "Operation cannot be performed in current state.")
        else -> structured(JsonRpcErrorCodes.INTERNAL_ERROR, CODE_INTERNAL, error.message ?: error.toString())
    }

    private fun buildErrorData(errorCode: String, details: Map<String, String>): JsonElement = buildJsonObject {
        put("errorCode", errorCode)
        details.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
    }
}
