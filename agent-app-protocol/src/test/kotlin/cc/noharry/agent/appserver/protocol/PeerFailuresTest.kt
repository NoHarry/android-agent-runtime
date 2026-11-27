package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** M2: whatever a handler throws, an Error too, is answered or logged, and the connection goes on; only fatal ones end it. */
class PeerFailuresTest {
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error -> uncaught += error })
    private val errors = CopyOnWriteArrayList<Throwable>()
    private val ask = RequestMethod("test/ask", String.serializer(), String.serializer())
    private val tell = NotificationMethod("test/tell", String.serializer())

    @After fun tearDown() = scope.cancel()

    @Test fun aRequestWhoseHandlerThrowsAnErrorIsAnsweredAndTheNextOneWorks() = runBlocking {
        val client = pair { text ->
            when (text) {
                "error" -> throw AssertionError("a handler's bug")
                "exception" -> throw IllegalStateException("STORAGE_FAILED: not mapped by the peer itself")
                else -> "ok $text"
            }
        }
        assertRefused(JsonRpcErrorCodes.INTERNAL_ERROR) { client.request(ask, "error") }
        assertRefused(JsonRpcErrorCodes.INTERNAL_ERROR) { client.request(ask, "exception") }
        assertEquals("ok again", withTimeout(TIMEOUT_MS) { client.request(ask, "again") })
        assertTrue("nothing reached the scope: $uncaught", uncaught.isEmpty())
    }

    @Test fun aNotificationWhoseHandlerThrowsAnErrorIsLoggedAndTheConnectionGoesOn() = runBlocking {
        val client = pair(onNotification = { throw AssertionError("a notification handler's bug") }) { text -> "ok $text" }
        client.notify(tell, "boom")
        assertEquals("ok after", withTimeout(TIMEOUT_MS) { client.request(ask, "after") })
        assertTrue("the failure was handed to onError: $errors", errors.any { it is AssertionError })
        assertTrue("nothing reached the scope: $uncaught", uncaught.isEmpty())
    }

    @Test fun aFatalErrorIsNotAnswered() = runBlocking {
        val client = pair { throw OutOfMemoryError("fatal") }
        try {
            withTimeout(500) { client.request(ask, "x") }
            fail("a fatal error was answered")
        } catch (expected: kotlinx.coroutines.TimeoutCancellationException) {
            // The request is never answered: the error went on up, to the scope (the process, in the app).
        }
        assertTrue("the fatal error reached the scope: $uncaught", uncaught.any { it is OutOfMemoryError })
    }

    /** A server peer answering [ask] with [handle], and a client peer talking to it. */
    private fun pair(onNotification: suspend (String) -> Unit = {}, handle: suspend (String) -> String): JsonRpcPeer {
        val (clientEnd, serverEnd) = InProcessChannels.pair()
        JsonRpcPeer(
            serverEnd, scope,
            onRequest = { request ->
                val params = cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.decodeFromJsonElement(String.serializer(), request.params!!)
                cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.encodeToJsonElement(String.serializer(), handle(params))
            },
            onNotification = { notification ->
                onNotification(cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.decodeFromJsonElement(String.serializer(), notification.params!!))
            },
            onError = { errors += it },
        ).start()
        return JsonRpcPeer(clientEnd, scope, onRequest = { null }, onNotification = {}).also { it.start() }
    }

    private suspend fun assertRefused(code: Int, block: suspend () -> Unit) {
        try {
            withTimeout(TIMEOUT_MS) { block() }
            fail("accepted")
        } catch (error: JsonRpcException) {
            assertEquals(code, error.code)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
