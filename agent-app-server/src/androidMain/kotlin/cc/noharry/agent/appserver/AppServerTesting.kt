package cc.noharry.agent.appserver

/**
 * Process-wide test reset helper for Android Robolectric host and sample tests (`TimerAgentTest`, `HabitsAgentTest`).
 * Stops active turns, releases `.flog` file locks, clears process-wide singletons, and clears `BootReceiver` listeners.
 */
@InternalAppServerApi
object AppServerTesting {
    suspend fun reset() {
        AndroidAppServerHost.resetForTests()
    }
}
