package cc.noharry.agent.androiduse

import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Verifies `:agent-kit` carries zero compile/runtime dependency on `:agent-app-server`: neither `AppServerPlugin`
 * nor `AndroidUsePlugin` is present on `:agent-kit`'s classpath.
 */
class WithoutTheAppServerTest {
    @Test
    fun kitCarriesNoAppServerClasses() {
        val loader = javaClass.classLoader
        assertThrows(ClassNotFoundException::class.java) { Class.forName(PLUGIN_API, false, loader) }
        assertThrows(ClassNotFoundException::class.java) { Class.forName(PLUGIN, false, loader) }
    }

    private companion object {
        const val PLUGIN_API = "cc.noharry.agent.appserver.server.AppServerPlugin"
        const val PLUGIN = "cc.noharry.agent.androiduse.appserver.AndroidUsePlugin"
    }
}
