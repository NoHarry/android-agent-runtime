package cc.noharry.agent.acp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual fun platformStdioAcpTransport(): AcpTransport =
    throw UnsupportedOperationException("Stdio ACP transport is not supported on iOS; pass an AcpTransport to AcpAgent.serve().")

internal actual val acpIoDispatcher: CoroutineDispatcher = Dispatchers.IO
