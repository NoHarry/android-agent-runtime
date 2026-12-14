package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer

/** Non-fatal handler failures (exceptions and AssertionErrors) are answered or reported without dropping the peer. */
class PeerFailuresTest {
    private val ask = RequestMethod("test/ask", String.serializer(), String.serializer())
    private val tell = NotificationMethod("test/tell", String.serializer())

    @Test fun aRequestWhoseHandlerThrowsAnErrorIsAnsweredAndTheNextOneWorks() = runTest {
        val uncaught = mutableListOf<Throwable>()
        val peerScope = CoroutineScope(SupervisorJob() + coroutineContext[ContinuationInterceptor]!! + CoroutineExceptionHandler { _, e -> uncaught += e })
        try {
            val client = pair(peerScope) { text ->
                when (text) {
                    "error" -> throw AssertionError("a handler's bug")
                    "exception" -> throw IllegalStateException("STORAGE_FAILED: not mapped by the peer itself")
                    else -> "ok $text"
                }
            }
            assertRefused(JsonRpcErrorCodes.INTERNAL_ERROR) { client.request(ask, "error") }
            assertRefused(JsonRpcErrorCodes.INTERNAL_ERROR) { client.request(ask, "exception") }
            assertEquals("ok again", withTimeout(TIMEOUT_MS) { client.request(ask, "again") })
            assertTrue(uncaught.isEmpty(), "nothing reached the scope: $uncaught")
        } finally {
            peerScope.cancel()
        }
    }

    @Test fun aNotificationWhoseHandlerThrowsAnErrorIsLoggedAndTheConnectionGoesOn() = runTest {
        val uncaught = mutableListOf<Throwable>()
        val errors = mutableListOf<Throwable>()
        val peerScope = CoroutineScope(SupervisorJob() + coroutineContext[ContinuationInterceptor]!! + CoroutineExceptionHandler { _, e -> uncaught += e })
        try {
            val client = pair(
                scope = peerScope,
                onError = { errors += it },
                onNotification = { throw AssertionError("a notification handler's bug") },
            ) { text -> "ok $text" }
            client.notify(tell, "boom")
            assertEquals("ok after", withTimeout(TIMEOUT_MS) { client.request(ask, "after") })
            assertTrue(errors.any { it is AssertionError }, "the failure was handed to onError: $errors")
            assertTrue(uncaught.isEmpty(), "nothing reached the scope: $uncaught")
        } finally {
            peerScope.cancel()
        }
    }

    private fun pair(
        scope: CoroutineScope,
        onError: (Throwable) -> Unit = {},
        onNotification: suspend (String) -> Unit = {},
        handle: suspend (String) -> String,
    ): JsonRpcPeer {
        val (clientEnd, serverEnd) = InProcessChannels.pair()
        JsonRpcPeer(
            serverEnd, scope,
            onRequest = { request ->
                val params = ProtocolJson.decodeFromJsonElement(String.serializer(), request.params!!)
                ProtocolJson.encodeToJsonElement(String.serializer(), handle(params))
            },
            onNotification = { notification ->
                onNotification(ProtocolJson.decodeFromJsonElement(String.serializer(), notification.params!!))
            },
            onError = onError,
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
