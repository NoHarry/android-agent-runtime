package cc.noharry.agent.store

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/** Runs the full [SessionStoreConformanceTest] suite against [MemorySessionStore]. */
@ExperimentalAgentRuntimeApi
class MemorySessionStoreConformanceTest : SessionStoreConformanceTest() {
    override suspend fun createStore(): SessionStore = MemorySessionStore()
}
