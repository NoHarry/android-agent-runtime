package cc.noharry.agent.acp

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * [AcpTransport] over a pair of streams, UTF-8, one message per line: `System.in`/`System.out` for an agent an editor
 * starts as a subprocess, or a socket's streams. Nothing else may write to [output] (on stdio, log to stderr).
 */
class StreamAcpTransport(private val input: InputStream, private val output: OutputStream) : AcpTransport {
    private val reader: BufferedReader = input.bufferedReader(Charsets.UTF_8)

    /** A read that is cancelled closes [input], which ends a socket's blocked read (a console's may wait for a line). */
    override suspend fun receive(): String? = coroutineScope {
        val line = async(Dispatchers.IO) { try { reader.readLine() } catch (_: IOException) { null } }
        try {
            line.await()
        } catch (cancelled: CancellationException) {
            runCatching { input.close() }
            throw cancelled
        }
    }

    override suspend fun send(message: String): Unit = withContext(Dispatchers.IO) {
        synchronized(output) {
            output.write(message.toByteArray(Charsets.UTF_8))
            output.write('\n'.code)
            output.flush()
        }
    }

    /** Closes the streams themselves: the reader's own close would wait for a read in progress. */
    override fun close() {
        runCatching { input.close() }
        runCatching { output.close() }
    }
}

internal actual fun platformStdioAcpTransport(): AcpTransport = StreamAcpTransport(System.`in`, System.out)

internal actual val acpIoDispatcher: CoroutineDispatcher = Dispatchers.IO
