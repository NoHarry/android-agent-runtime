package cc.noharry.agent.transport

import okio.IOException

internal actual class NetworkAddressDeniedException actual constructor(hostname: String) :
    IOException("Network target resolves only to denied addresses: $hostname")
