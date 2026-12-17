package cc.noharry.agent.appserver.android

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.util.Log
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.transport.LineMessageChannel
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * UID-authenticated Android `localabstract:<name>` debug JSON-RPC socket server attaching
 * line-delimited clients directly to canonical [AppServer]. Allows only this app UID, ADB shell (2000), or root (0).
 */
@ExperimentalAppServerApi
class DebugLocalSocketServer(
    private val server: AppServer,
    val socketName: String,
    private val onError: (Throwable) -> Unit = {},
) {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var listeningSocket: LocalServerSocket? = null

    fun start(): Boolean {
        val opened = try {
            LocalServerSocket(socketName)
        } catch (taken: IOException) {
            Log.w(TAG, "Debug socket '$socketName' not opened: ${taken.message}")
            return false
        }
        listeningSocket = opened
        ioScope.launch { acceptLoop(opened) }
        Log.i(TAG, "Debug socket listening on localabstract:$socketName")
        return true
    }

    fun close() {
        runCatching { listeningSocket?.close() }
        listeningSocket = null
        ioScope.cancel()
    }

    private fun acceptLoop(opened: LocalServerSocket) {
        while (true) {
            val peer = try {
                opened.accept()
            } catch (closed: IOException) {
                onError(closed)
                return
            }
            if (isAllowedPeer(peer)) attachPeer(peer) else refusePeer(peer)
        }
    }

    private fun isAllowedPeer(peer: LocalSocket): Boolean {
        val uid = runCatching { peer.peerCredentials.uid }.getOrNull() ?: return false
        return uid == Process.myUid() || uid == SHELL_UID || uid == ROOT_UID
    }

    private fun attachPeer(peer: LocalSocket) {
        lateinit var channel: LineMessageChannel
        channel = LineMessageChannel(
            input = peer.inputStream,
            output = peer.outputStream,
            scope = ioScope,
            onBadLine = { line, bad ->
                JsonRpcCodec.answerTo(line, bad)?.let { answer -> ioScope.launch { runCatching { channel.send(answer) } } }
            },
            onReadError = onError,
            onClosed = { runCatching { peer.close() } },
            capacity = SOCKET_QUEUE_LIMIT,
        )
        server.attach(channel)
    }

    private fun refusePeer(peer: LocalSocket) {
        Log.w(TAG, "Debug socket refused uid=${runCatching { peer.peerCredentials.uid }.getOrNull()}")
        runCatching { peer.close() }
    }

    private companion object {
        const val TAG = "DebugLocalSocketServer"
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
        const val SOCKET_QUEUE_LIMIT = 4_096
    }
}
