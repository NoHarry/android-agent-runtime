package cc.noharry.agent.appserver.protocol.jsonrpc

/** An error no handler should go on after: on JVM/Android, a VM or linkage failure. */
internal expect fun Throwable.isFatal(): Boolean
