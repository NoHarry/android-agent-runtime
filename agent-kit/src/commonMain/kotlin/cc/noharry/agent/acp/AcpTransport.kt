package cc.noharry.agent.acp

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel

/**
 * One ACP connection: JSON-RPC messages, one per line, in both directions. The protocol defines stdio; a host on a
 * device serves the same messages over any transport pair it accepts (a local socket, a WebSocket bridge, or an
 * in-memory coroutine channel pair).
 * [AcpAgent.serve] closes the transport when the connection ends.
 */
interface AcpTransport : AutoCloseable {
    /** The next message, without its line end; null when the other side closed the connection. */
    suspend fun receive(): String?

    /** Writes [message] (one line of JSON, no line break inside) and flushes it. */
    suspend fun send(message: String)
}

/**
 * A multiplatform in-memory [AcpTransport] backed by Kotlin coroutine channels: messages written with [send] go to
 * [outgoing] and messages read with [receive] come from [incoming]. Use [pair] to create two connected ends where
 * what one end sends, the other receives.
 */
@OptIn(ExperimentalAtomicApi::class)
class ChannelAcpTransport(
    private val incoming: ReceiveChannel<String>,
    private val outgoing: SendChannel<String>,
) : AcpTransport {
    private val closed = AtomicBoolean(false)

    override suspend fun receive(): String? {
        if (closed.load()) return null
        val result = incoming.receiveCatching()
        if (result.isSuccess) return if (closed.load()) null else result.getOrThrow()
        val cause = result.exceptionOrNull()
        if (cause != null && !(closed.load() && cause is CancellationException)) throw cause
        return null
    }

    override suspend fun send(message: String) {
        outgoing.send(message)
    }

    override fun close() {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        outgoing.close()
        val incomingChannel = incoming as? Channel<*>
        if (incomingChannel != null) incomingChannel.close() else incoming.cancel()
    }

    companion object {
        /**
         * Creates two connected [ChannelAcpTransport] ends (for example, client and agent): what one end sends, the
         * other receives. Closing either end closes its outgoing pipe so the peer's [receive] returns `null`.
         */
        fun pair(
            capacity: Int = Channel.BUFFERED,
            onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
        ): Pair<ChannelAcpTransport, ChannelAcpTransport> {
            val firstToSecond = Channel<String>(capacity, onBufferOverflow)
            val secondToFirst = Channel<String>(capacity, onBufferOverflow)
            return ChannelAcpTransport(secondToFirst, firstToSecond) to ChannelAcpTransport(firstToSecond, secondToFirst)
        }
    }
}

internal expect fun platformStdioAcpTransport(): AcpTransport

internal expect val acpIoDispatcher: CoroutineDispatcher
