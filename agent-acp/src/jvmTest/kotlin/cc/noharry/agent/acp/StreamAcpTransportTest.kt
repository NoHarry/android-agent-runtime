package cc.noharry.agent.acp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamAcpTransportTest {
    @Test
    fun streamTransportFramesUtf8LinesAndReturnsNullAtEof() = runBlocking {
        val input = ByteArrayInputStream("{\"a\":1}\n{\"b\":\"你好\"}\n".toByteArray(Charsets.UTF_8))
        val output = ByteArrayOutputStream()
        val transport = StreamAcpTransport(input, output)

        assertEquals("""{"a":1}""", transport.receive())
        assertEquals("""{"b":"你好"}""", transport.receive())
        assertNull(transport.receive())

        transport.send("""{"ok":true}""")
        transport.send("""{"msg":"世界"}""")
        assertEquals("{\"ok\":true}\n{\"msg\":\"世界\"}\n", output.toString(Charsets.UTF_8.name()))
        transport.close()
    }

    @Test
    fun closingStreamTransportUnblocksReceive() = runBlocking {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val transport = StreamAcpTransport(pipeIn, ByteArrayOutputStream())
        val reading = async { transport.receive() }
        transport.close()
        assertNull(reading.await())
        pipeOut.close()
    }
}
