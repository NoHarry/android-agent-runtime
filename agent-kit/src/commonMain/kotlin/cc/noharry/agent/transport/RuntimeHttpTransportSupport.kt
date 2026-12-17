package cc.noharry.agent.transport

import cc.noharry.agent.spi.InternalAgentRuntimeApi

/** Redirect-safe default transport for runtime callers (MCP / WebFetch) that must not replay headers on redirect. */
@InternalAgentRuntimeApi
expect fun redirectSafeHttpTransport(): HttpTransport

/**
 * Returns a transport view that executes non-retryable calls with strict single-attempt semantics
 * (isolated zero-idle connection pool + disabled retries/redirects) when backed by a built-in client.
 */
internal expect fun HttpTransport.forStrictSingleAttempt(): HttpTransport

internal fun HttpRequest.hasMcpProtocolHeaders(): Boolean =
    headers.keys.any { it.lowercase() in MCP_PROTOCOL_HEADERS }

private val MCP_PROTOCOL_HEADERS = setOf(
    "mcp-protocol-version",
    "mcp-session-id",
    "mcp-method",
    "mcp-name",
)
