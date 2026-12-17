package cc.noharry.agent.models

import cc.noharry.agent.transport.HttpTransport

internal expect fun currentEpochMillis(): Long

/** Returns redirects as HTTP responses. Custom transports must also disable automatic redirects. */
public expect fun defaultAgentModelsHttpTransport(): HttpTransport
