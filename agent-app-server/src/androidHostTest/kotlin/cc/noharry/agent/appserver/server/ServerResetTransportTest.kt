package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ServerInfo
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Even a peer whose transport jobs have not started owns a pipe that reset must close. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerResetTransportTest {
    @Test fun resetClosesAnUninitializedConnectionBeforeItsTransportCoroutinesStart() = runTest {
        val peerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val hub = ServerHub(unused(), unused(), Dispatchers.Unconfined, peerScope, ServerInfo("reset-transport"))
        val (client, server) = InProcessChannels.pair()
        try {
            hub.connect(server)
            assertEquals("No handshake has subscribed the connection yet", 0, hub.connectionCount)
            hub.closeForTests()
            assertTrue("Cancellation before peer.start executes must still close its channel", client.incoming.isClosedForReceive)
            assertFalse(peerScope.isActive)
        } finally { client.close(); peerScope.cancel() }
    }

    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("No backend call was expected: ${method.name}")
    } as T
}
