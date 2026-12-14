package cc.noharry.agent.appserver.models

import cc.noharry.agent.transport.HttpTransport

/** Platform default [HttpTransport] (OkHttp on JVM/Android, Darwin NSURLSession on iOS). */
internal expect fun defaultModelsHttpTransport(): HttpTransport
