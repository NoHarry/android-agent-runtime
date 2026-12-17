package cc.noharry.agent.store.file

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.SessionStoreConformanceTest
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.store.file.platform.FlogConfig
import kotlinx.coroutines.Dispatchers

/** Runs all 12 `:agent-store` conformance invariants against [FlogSessionStore] in `BARRIER_SYNC` mode. */
@ExperimentalAgentRuntimeApi
class FlogBarrierSyncConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore = FlogSessionStore(
        profileRoot = "/profile-barrier",
        config = FlogConfig(defaultDurability = DurabilityMode.BARRIER_SYNC),
        fileStore = InMemoryFaultFileStore(),
        ioDispatcher = Dispatchers.Default,
    )
}

/** Runs all 12 `:agent-store` conformance invariants against [FlogSessionStore] in `STRICT_SYNC` mode. */
@ExperimentalAgentRuntimeApi
class FlogStrictSyncConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore = FlogSessionStore(
        profileRoot = "/profile-strict",
        config = FlogConfig(defaultDurability = DurabilityMode.STRICT_SYNC),
        fileStore = InMemoryFaultFileStore(),
        ioDispatcher = Dispatchers.Default,
    )
}

/** Runs all 12 `:agent-store` conformance invariants against [FlogSessionStore] in `NO_SYNC` mode. */
@ExperimentalAgentRuntimeApi
class FlogNoSyncConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore = FlogSessionStore(
        profileRoot = "/profile-nosync",
        config = FlogConfig(defaultDurability = DurabilityMode.NO_SYNC),
        fileStore = InMemoryFaultFileStore(),
        ioDispatcher = Dispatchers.Default,
    )
}
