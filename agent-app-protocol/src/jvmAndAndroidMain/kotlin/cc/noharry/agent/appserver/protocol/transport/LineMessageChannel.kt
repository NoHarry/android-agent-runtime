package cc.noharry.agent.appserver.protocol.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A JVM/Android connection over a byte stream (a socket or pipe), one JSON message per line. A line that is not a
 * message is passed to [onBadLine] and skipped; the reader stops when the stream ends and applies backpressure through
 * its bounded [incoming] channel when [onBufferOverflow] is [BufferOverflow.SUSPEND].
 */
class LineMessageChannel(
    private val input: InputStream,
    private val output: OutputStream,
    scope: CoroutineScope,
    private val onBadLine: (String, JsonRpcException) -> Unit = { _, _ -> },
    /** The stream failed under the reader; it is then treated as ended. */
    private val onReadError: (IOException) -> Unit = {},
    private val onClosed: () -> Unit = {},
    capacity: Int = DEFAULT_CHANNEL_CAPACITY,
    onBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND,
    onDropped: (JsonRpcMessage) -> Unit = {},
) : MessageChannel {
    private val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    private val writer: Writer = OutputStreamWriter(output, Charsets.UTF_8)
    private val writeLock = Mutex()
    private val received = Channel<JsonRpcMessage>(capacity, onBufferOverflow) { dropped -> onDropped(dropped) }
    override val incoming: ReceiveChannel<JsonRpcMessage> = received
    private val readLoop: Job = scope.launch(Dispatchers.IO) { readLines() }

    /** Writes [message] as one line; a stream that closed reads as a closed channel. */
    override suspend fun send(message: JsonRpcMessage) {
        val line = JsonRpcCodec.encode(message)
        writeLock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    writer.write(line)
                    writer.write("\n")
                    writer.flush()
                } catch (closed: IOException) {
                    throw ClosedSendChannelException(closed.message)
                }
            }
        }
    }

    override fun close() = close(null)

    override fun close(cause: Throwable?) {
        readLoop.cancel()
        received.close(cause)
        runCatching { output.close() }
        runCatching { input.close() }
        onClosed()
    }

    private suspend fun readLines() {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val message = try {
                    JsonRpcCodec.decode(line)
                } catch (bad: JsonRpcException) {
                    onBadLine(line, bad)
                    continue
                }
                received.send(message)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: IOException) {
            onReadError(failed)
        } finally {
            received.close()
        }
    }
}
