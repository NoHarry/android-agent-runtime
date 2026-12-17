package cc.noharry.agent.appserver.sample

import android.app.Application
import cc.noharry.agent.appserver.AndroidAppServerHost

/** Starts the canonical app server with nothing of its own: no extra permissions, components, or plugins. */
class SampleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidAppServerHost.install(this, serverName = "agent-app-sample")
    }
}
