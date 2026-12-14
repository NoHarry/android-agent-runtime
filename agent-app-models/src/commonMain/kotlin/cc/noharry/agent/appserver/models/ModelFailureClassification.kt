package cc.noharry.agent.appserver.models

import cc.noharry.agent.appserver.AppServerPluginApi
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch

/**
 * Wraps [delegate] so failed model calls are reclassified with the service's [ModelErrorRule]s and generic wire
 * protocol rules across JVM, Android, and iOS.
 */
@AppServerPluginApi
class ClassifiedCoreModelClient(
    private val delegate: ModelClient,
    private val knownHost: Boolean = false,
    private val classify: (ModelServiceFailure) -> ModelServiceFailureKind?,
) : ModelClient {
    @OptIn(ExperimentalAgentRuntimeApi::class)
    override val providerConcurrency: ProviderConcurrencyDeclaration
        get() = delegate.providerConcurrency

    override fun supportsImageInput(model: ModelRef?): Boolean = delegate.supportsImageInput(model)

    @OptIn(ExperimentalAgentRuntimeApi::class)
    override fun prepare(request: ModelRequest): ModelRequest = delegate.prepare(request)

    @OptIn(ExperimentalAgentRuntimeApi::class)
    override fun wireProfile(request: ModelRequest): String = delegate.wireProfile(request)

    override fun complete(request: ModelRequest): Flow<ModelEvent> =
        delegate.complete(request).catch { error ->
            throw if (error is ModelClientException) reclassify(error) else error
        }

    private fun reclassify(error: ModelClientException): ModelClientException {
        val failure = error.toModelServiceFailure()
        val matched = classify(failure)
        val kind = matched ?: failure.genericKind() ?: return error
        val recoverable = if (matched == null && !knownHost && failure.status == HTTP_TOO_MANY_REQUESTS) {
            error.recoverable
        } else {
            kind.recoverable
        }
        if (kind.code == error.code && recoverable == error.recoverable) return error
        return ModelClientException(code = kind.code, recoverable = recoverable, message = error.message, cause = error)
    }
}

/** Extracts HTTP status, response snippet, error code, and timeout state from a [ModelClientException]. */
@AppServerPluginApi
fun ModelClientException.toModelServiceFailure(): ModelServiceFailure {
    val http = HTTP_FAILURE_REGEX.find(message)
    val timedOut = code == RuntimeErrorCode.PROVIDER_TIMEOUT || hasTimeoutCause(cause)
    return ModelServiceFailure(
        status = http?.groupValues?.get(1)?.toIntOrNull(),
        body = http?.groupValues?.get(2).orEmpty(),
        code = code,
        timedOut = timedOut,
    )
}

/** First matching failure kind in [rules], or null when none matches. */
@AppServerPluginApi
fun ModelServiceFailure.kindBy(rules: List<ModelErrorRule>): ModelServiceFailureKind? =
    rules.firstOrNull { it.matches(this) }?.kind

/** Generic OpenAI/Anthropic wire-protocol failure classification when no service-specific rule matched. */
@AppServerPluginApi
fun ModelServiceFailure.genericKind(): ModelServiceFailureKind? = when {
    timedOut || status == HTTP_REQUEST_TIMEOUT || status == HTTP_GATEWAY_TIMEOUT -> ModelServiceFailureKind.TIMEOUT
    body.contains(QUOTA_CODE, ignoreCase = true) || status == HTTP_PAYMENT_REQUIRED -> ModelServiceFailureKind.QUOTA
    body.contains(CONTEXT_CODE, ignoreCase = true) -> ModelServiceFailureKind.CONTEXT_WINDOW
    status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN || body.contains(AUTH_TYPE) -> ModelServiceFailureKind.AUTH
    status == HTTP_TOO_MANY_REQUESTS || body.contains(RATE_LIMIT_TYPE) -> ModelServiceFailureKind.RATE_LIMIT
    (status != null && status in HTTP_SERVER_ERRORS) || body.contains(OVERLOADED_TYPE) -> ModelServiceFailureKind.SERVER
    else -> null
}

private fun hasTimeoutCause(root: Throwable?): Boolean =
    generateSequence(root) { it.cause }.any { error ->
        val name = error::class.simpleName.orEmpty()
        name.contains("Timeout", ignoreCase = true) ||
            name == "InterruptedIOException" ||
            error.message?.contains("timed out", ignoreCase = true) == true
    }

private val HTTP_FAILURE_REGEX = Regex("""provider HTTP (\d{3})\.(?: Response: (.*))?""", RegexOption.DOT_MATCHES_ALL)
private const val QUOTA_CODE = "insufficient_quota"
private const val CONTEXT_CODE = "context_length_exceeded"
private const val AUTH_TYPE = "authentication_error"
private const val RATE_LIMIT_TYPE = "rate_limit_error"
private const val OVERLOADED_TYPE = "overloaded_error"
private const val HTTP_PAYMENT_REQUIRED = 402
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_GATEWAY_TIMEOUT = 504
private val HTTP_SERVER_ERRORS = 500..599
