package cc.noharry.agent.store.file

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.SessionStoreConformanceTest
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import java.nio.file.Files

/** Q1: Real filesystem JVM conformance suite across all 3 [DurabilityMode] tiers. */
@ExperimentalAgentRuntimeApi
class JvmFlogBarrierConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore {
        val dir = Files.createTempDirectory("flog-q1-barrier-").toAbsolutePath().toString()
        return FlogSessionStore(dir, FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC))
    }
}

@ExperimentalAgentRuntimeApi
class JvmFlogStrictConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore {
        val dir = Files.createTempDirectory("flog-q1-strict-").toAbsolutePath().toString()
        return FlogSessionStore(dir, FlogConfig(defaultDurability = DurabilityMode.STRICT_SYNC))
    }
}

@ExperimentalAgentRuntimeApi
class JvmFlogNoSyncConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore {
        val dir = Files.createTempDirectory("flog-q1-nosync-").toAbsolutePath().toString()
        return FlogSessionStore(dir, FlogConfig(defaultDurability = DurabilityMode.NO_SYNC))
    }
}
