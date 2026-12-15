package cc.noharry.agent.kernel.core.tools
import cc.noharry.agent.spi.ExecEngine
import cc.noharry.agent.spi.ExecRequest
import cc.noharry.agent.spi.ExecResult
import cc.noharry.agent.spi.ExecToolBridge
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.InternalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ProviderConcurrencyMode
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.kernel.core.PlatformConcurrentMap
import cc.noharry.agent.kernel.core.PlatformWeakRef
import cc.noharry.agent.kernel.core.identityHashCodeOf
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Per-provider hard-cap limiter keyed by provider object identity, not serverId/string.
 *
 * Direct [ProviderConcurrencyMode.SESSION_FACTORY] instances fail closed because factory
 * registration is required. Cancellation releases the acquired permit, including waiters
 * still blocked on acquire.
 *
 * Serialized providers are fail-safe non-reentrant: a same-coroutine nested [withPermit] waits
 * on the same permit. Do not add a mutable coroutine-context bypass; a sound same-coroutine
 * or non-child reentrancy model remains factory composition debt.
 *
 * [close] is terminal: new permits are rejected and the map cannot be resurrected.
 * Drain in-flight work first. [evict] is race-safe for a provider identity so a
 * concurrent permit cannot leave a surviving entry after session close.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ProviderConcurrencyLimiter {
    @Volatile
    private var closed = false
    private val evicted = PlatformConcurrentMap<WeakIdentityKey, Boolean>()
    private val semaphores = PlatformConcurrentMap<IdentityKey, Semaphore>()

    suspend fun <T> withPermit(provider: ToolProvider, action: suspend () -> T): T =
        withPermit(provider, provider.providerConcurrency, action)

    suspend fun <T> withPermit(client: ModelClient, action: suspend () -> T): T =
        withPermit(client, client.providerConcurrency, action)

    suspend fun <T> withPermit(engine: ExecEngine, action: suspend () -> T): T =
        withPermit(engine, engine.providerConcurrency, action)

    suspend fun <T> withPermit(
        provider: Any,
        declaration: ProviderConcurrencyDeclaration,
        action: suspend () -> T,
    ): T {
        requireSupportedDirectProvider(declaration)
        return semaphoreFor(provider, declaration).withPermit { action() }
    }

    fun close() {
        closed = true
        semaphores.clear()
        evicted.clear()
    }

    fun evict(provider: Any) {
        val key = IdentityKey(provider)
        evicted[WeakIdentityKey(provider)] = true
        semaphores.remove(key)
    }

    /** @suppress */
    @InternalAgentRuntimeApi
    fun cachedEntryCountForTests(): Int = semaphores.size

    private fun semaphoreFor(
        provider: Any,
        declaration: ProviderConcurrencyDeclaration,
    ): Semaphore {
        ensureAccepting(provider)
        val key = IdentityKey(provider)
        val semaphore = semaphores.compute(key) { _, existing ->
            ensureAccepting(provider)
            existing ?: Semaphore(declaration.maxConcurrentCalls)
        }
        if (closed || isEvicted(provider)) {
            if (semaphore != null) {
                semaphores.remove(key, semaphore)
            }
            ensureAccepting(provider)
        }
        return checkNotNull(semaphore) {
            if (closed) LIMITER_CLOSED_MESSAGE else LIMITER_EVICTED_MESSAGE
        }
    }

    private fun ensureAccepting(provider: Any) {
        check(!closed) { LIMITER_CLOSED_MESSAGE }
        check(!isEvicted(provider)) { LIMITER_EVICTED_MESSAGE }
    }

    private fun isEvicted(provider: Any): Boolean = evicted[WeakIdentityKey(provider)] == true
}

/**
 * Enforces a runtime-global model semaphore and the delegate client's declaration around the
 * full Flow collection. Acquire order is global then provider. Builder installs one shared
 * limiter so multi-session model and compaction calls share identity caps.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ConcurrencyLimitedModelClient(
    private val delegate: ModelClient,
    private val limiter: ProviderConcurrencyLimiter = ProviderConcurrencyLimiter(),
    maxConcurrentModelCalls: Int = DEFAULT_MAX_CONCURRENT_MODEL_CALLS,
) : ModelClient {
    private val globalModelSemaphore: Semaphore

    override val providerConcurrency: ProviderConcurrencyDeclaration = delegate.providerConcurrency

    init {
        require(maxConcurrentModelCalls > 0) { "maxConcurrentModelCalls must be positive." }
        requireSupportedDirectProvider(delegate.providerConcurrency)
        globalModelSemaphore = Semaphore(maxConcurrentModelCalls)
    }

    override fun prepare(request: ModelRequest): ModelRequest = delegate.prepare(request)

    override fun wireProfile(request: ModelRequest): String = delegate.wireProfile(request)

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        globalModelSemaphore.withPermit {
            limiter.withPermit(delegate) {
                delegate.complete(request).collect { emit(it) }
            }
        }
    }
}

/**
 * Enforces the delegate engine's declaration around the full suspend [run]. The existing
 * global tool permit stays outer: session → tool → provider. Direct SESSION_FACTORY fails
 * closed at construction.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ConcurrencyLimitedExecEngine(
    private val delegate: ExecEngine,
    private val limiter: ProviderConcurrencyLimiter = ProviderConcurrencyLimiter(),
) : ExecEngine {
    override val providerConcurrency: ProviderConcurrencyDeclaration = delegate.providerConcurrency

    init {
        requireSupportedDirectProvider(delegate.providerConcurrency)
    }

    override suspend fun run(request: ExecRequest, bridge: ExecToolBridge): ExecResult =
        withDelegate { it.run(request, bridge) }

    suspend fun <T> withDelegate(action: suspend (ExecEngine) -> T): T =
        limiter.withPermit(delegate) { action(delegate) }
}

/** Run the start/flush and the body under one permit, including when the host supplies a serialized engine. */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal suspend fun <T> ExecEngine.withEnginePermit(action: suspend (ExecEngine) -> T): T =
    if (this is ConcurrencyLimitedExecEngine) withDelegate(action) else action(this)

internal const val DEFAULT_MAX_CONCURRENT_MODEL_CALLS = 4

@OptIn(ExperimentalAgentRuntimeApi::class)
internal fun requireSupportedDirectProvider(declaration: ProviderConcurrencyDeclaration) {
    check(declaration.mode != ProviderConcurrencyMode.SESSION_FACTORY) {
        DIRECT_SESSION_FACTORY_MESSAGE
    }
}

private class IdentityKey(private val ref: Any) {
    override fun equals(other: Any?): Boolean = other is IdentityKey && ref === other.ref

    override fun hashCode(): Int = identityHashCodeOf(ref)
}

private class WeakIdentityKey(ref: Any) {
    private val identity = identityHashCodeOf(ref)
    private val ref = PlatformWeakRef(ref)

    override fun equals(other: Any?): Boolean {
        if (other !is WeakIdentityKey) return false
        val left = ref.get()
        val right = other.ref.get()
        return left != null && left === right
    }

    override fun hashCode(): Int = identity
}

private const val LIMITER_CLOSED_MESSAGE = "ProviderConcurrencyLimiter is closed."
private const val LIMITER_EVICTED_MESSAGE = "ProviderConcurrencyLimiter evicted this provider."
private const val DIRECT_SESSION_FACTORY_MESSAGE =
    "Direct SESSION_FACTORY instances fail because factory registration is required."
