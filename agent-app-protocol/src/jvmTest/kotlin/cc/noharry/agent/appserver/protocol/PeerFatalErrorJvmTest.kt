package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** JVM-specific regression test: fatal VM errors (e.g. [OutOfMemoryError]) escalate rather than returning JSON-RPC errors. */
class PeerFatalErrorJvmTest {
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> uncaught += error })
    private val ask = RequestMethod("test/ask", String.serializer(), String.serializer())

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aFatalErrorIsNotAnswered() = runBlocking {
        val (clientEnd, serverEnd) = InProcessChannels.pair()
        JsonRpcPeer(
            serverEnd,
            scope,
            onRequest = { throw OutOfMemoryError("fatal") },
            onNotification = {},
        ).start()
        val client = JsonRpcPeer(clientEnd, scope, onRequest = { null }, onNotification = {}).also { it.start() }
        try {
            withTimeout(500) { client.request(ask, "x") }
            fail("a fatal error was answered")
        } catch (_: TimeoutCancellationException) {
            // Expected: fatal VM errors propagate to the scope rather than being answered.
        }
        assertTrue("the fatal error reached the scope: $uncaught", uncaught.any { it is OutOfMemoryError })
    }
}
