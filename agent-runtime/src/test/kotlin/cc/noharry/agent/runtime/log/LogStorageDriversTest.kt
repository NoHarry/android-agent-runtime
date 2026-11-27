package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.log.store.JdbcLogStorage
import cc.noharry.agent.runtime.log.store.LogStorageDrivers
import cc.noharry.agent.runtime.log.store.MemoryLogStorage
import java.io.File
import java.net.URLClassLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** Which driver a runtime's log store uses (`docs/design/log-as-source-detail.md` 1.2). */
class LogStorageDriversTest {
    private val root = File("conversations")

    @Test
    fun withoutStorageItIsTheMemoryDriver() {
        assertEquals(MemoryLogStorage.NAME, LogStorageDrivers.choose(root = null, configured = JdbcLogStorage.Factory()).name)
        assertEquals(MemoryLogStorage.NAME, AgentRuntimeBuilder.create().inMemory().logStorageDriver().name)
    }

    @Test
    fun buildingWithoutStorageOrInMemoryFailsFast() {
        val failure = assertThrows(IllegalStateException::class.java) {
            AgentRuntimeBuilder.create().buildStore()
        }
        val message = failure.message.orEmpty()
        assert(message.contains("storage(dir)") && message.contains("inMemory()")) { message }
    }

    @Test
    fun aConfiguredDriverComesFirst() {
        val configured = MemoryLogStorage.Factory()
        assertSame(configured, LogStorageDrivers.choose(root, configured))
        assertSame(configured, AgentRuntimeBuilder.create().storage(root).storageDriver(configured).logStorageDriver())
    }

    @Test
    fun onAPlainJvmItIsJdbcWhenTheDriverIsThere() {
        assertEquals(JdbcLogStorage.NAME, LogStorageDrivers.choose(root, configured = null, vmName = "OpenJDK 64-Bit Server VM").name)
        assertEquals(JdbcLogStorage.NAME, LogStorageDrivers.choose(root, configured = null, vmName = "Dalvik").name)
        assertEquals(JdbcLogStorage.NAME, AgentRuntimeBuilder.create().storage(root).logStorageDriver().name)
    }

    @Test
    fun withoutSqliteTheChoiceFailsNamingTheDependency() {
        val bare = URLClassLoader(emptyArray(), ClassLoader.getPlatformClassLoader())
        val failure = assertThrows(IllegalStateException::class.java) {
            LogStorageDrivers.choose(root, configured = null, vmName = "OpenJDK 64-Bit Server VM", loader = bare)
        }
        assertEquals(
            "storage(dir) needs SQLite: add cc.noharry:agent-runtime-android on Android, or org.xerial:sqlite-jdbc on the JVM",
            failure.message,
        )
    }
}
