package cc.noharry.agent.appserver.packages

import kotlin.concurrent.Volatile

/**
 * iOS JavaScript sandbox facade supporting a host-injectable [JsSandboxEngine] (for example, backed by
 * JavaScriptCore on Apple platforms). When no host engine is installed, [available] is `false` and execution throws
 * a clear [UnsupportedOperationException].
 */
internal object IosJsSandbox : JsSandboxEngine {
    override val name: String = "ios-js-sandbox"

    @Volatile
    private var installedEngine: JsSandboxEngine? = null

    override val available: Boolean
        get() = installedEngine?.available == true

    /** Installs (or clears when null) the host-provided iOS JavaScript sandbox engine. */
    fun install(engine: JsSandboxEngine?) {
        installedEngine = engine
    }

    /** Returns the currently installed iOS sandbox engine, or null if none is registered. */
    fun installed(): JsSandboxEngine? = installedEngine

    override fun openSession(limits: JsSandboxLimits): JsSandboxSession {
        val delegate = installedEngine ?: throw UnsupportedOperationException(UNSUPPORTED_MESSAGE)
        return delegate.openSession(limits)
    }

    override suspend fun execute(request: JsSandboxRequest, bridge: JsHostBridge): JsSandboxResult {
        val delegate = installedEngine ?: throw UnsupportedOperationException(UNSUPPORTED_MESSAGE)
        return delegate.execute(request, bridge)
    }

    internal const val UNSUPPORTED_MESSAGE =
        "No iOS JavaScript sandbox engine is installed. Register a JsSandboxEngine (for example, backed by " +
            "JavaScriptCore) via IosJsSandbox.install(...)."
}
