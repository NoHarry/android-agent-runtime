package cc.noharry.agent.appserver.runtime

import java.util.concurrent.atomic.AtomicReference

/** Resets an existing gateway without initializing the Android execution singleton in plain JVM tests. */
internal object RuntimeSessionStoreReset {
    private val reset = AtomicReference<(() -> Unit)?>(null)

    fun register(action: () -> Unit) { reset.set(action) }

    fun run() { reset.getAndSet(null)?.invoke() }
}
