package cc.noharry.agent.appserver.protocol.jsonrpc

internal actual fun Throwable.isFatal(): Boolean = this is VirtualMachineError || this is LinkageError
