package cc.noharry.agent.transport

import java.net.UnknownHostException

internal actual class NetworkAddressDeniedException actual constructor(hostname: String) :
    UnknownHostException("Network target resolves only to denied addresses: $hostname")
