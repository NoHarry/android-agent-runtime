@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.appserver.InternalAppServerApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.runtime.RuntimeSessionStoreReset
import org.junit.Assert.assertEquals
import org.junit.Test

/** Deliberately runs without Robolectric or a Main dispatcher, as host plugin unit tests do. */
class AppServerTestingResetTest {
    @Test fun resettingAnUnstartedServerDoesNotRequireAndroidMainLooper() {
        AppServerTesting.reset()
        AppServerTesting.reset()
    }

    @Test fun resettingReleasesOnlyTheGatewayThatWasAlreadyRegistered() {
        var resets = 0
        RuntimeSessionStoreReset.register { resets++ }
        AppServerTesting.reset()
        AppServerTesting.reset()
        assertEquals(1, resets)
    }
}
