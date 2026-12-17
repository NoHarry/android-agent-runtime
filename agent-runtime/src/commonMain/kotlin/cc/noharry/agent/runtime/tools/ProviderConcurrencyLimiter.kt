package cc.noharry.agent.runtime.tools

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ProviderConcurrencyMode
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Pure-KMP per-provider hard-cap limiter keyed by exact provider object identity (`===`).
 *
 * Direct [ProviderConcurrencyMode.SESSION_FACTORY] instances fail closed. Cancellation releases
 * the acquired permit, including waiters still blocked on acquire. [close] is terminal.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ProviderConcurrencyLimiter {
    private class IdentityEntry(val provider: Any, val semaphore: Semaphore)

    @Volatile
    private var closed = false
    private val mutex = Mutex()
    private val entries = mutableListOf<IdentityEntry>()
    private val evicted = mutableListOf<Any>()

    suspend fun <T> withPermit(provider: ToolProvider, action: suspend () -> T): T =
        withPermit(provider, provider.providerConcurrency, action)

    suspend fun <T> withPermit(client: ModelClient, action: suspend () -> T): T =
        withPermit(client, client.providerConcurrency, action)

    suspend fun <T> withPermit(
        provider: Any,
        declaration: ProviderConcurrencyDeclaration,
        action: suspend () -> T,
    ): T {
        requireSupportedDirectProvider(declaration)
        return semaphoreFor(provider, declaration).withPermit { action() }
    }

    suspend fun close() {
        closed = true
        mutex.withLock {
            entries.clear()
            evicted.clear()
        }
    }

    suspend fun evict(provider: Any) {
        mutex.withLock {
            if (evicted.none { it === provider }) evicted += provider
            entries.removeAll { it.provider === provider }
        }
    }

    private suspend fun semaphoreFor(
        provider: Any,
        declaration: ProviderConcurrencyDeclaration,
    ): Semaphore = mutex.withLock {
        check(!closed) { LIMITER_CLOSED_MESSAGE }
        check(evicted.none { it === provider }) { LIMITER_EVICTED_MESSAGE }
        entries.firstOrNull { it.provider === provider }?.semaphore
            ?: Semaphore(declaration.maxConcurrentCalls).also { entries += IdentityEntry(provider, it) }
    }
}

@OptIn(ExperimentalAgentRuntimeApi::class)
internal fun requireSupportedDirectProvider(declaration: ProviderConcurrencyDeclaration) {
    check(declaration.mode != ProviderConcurrencyMode.SESSION_FACTORY) {
        DIRECT_SESSION_FACTORY_MESSAGE
    }
}

private const val LIMITER_CLOSED_MESSAGE = "ProviderConcurrencyLimiter is closed."
private const val LIMITER_EVICTED_MESSAGE = "ProviderConcurrencyLimiter evicted this provider."
private const val DIRECT_SESSION_FACTORY_MESSAGE =
    "Direct SESSION_FACTORY instances fail because factory registration is required."
