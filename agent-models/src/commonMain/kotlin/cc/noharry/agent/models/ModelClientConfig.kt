package cc.noharry.agent.models

import cc.noharry.agent.model.ServerSideSearchCapability

/** Explicit credentials passed to [ModelClientConfig] without leaking secrets across providers. */
sealed interface ModelAuth {
    data class ApiKey(val value: String) : ModelAuth {
        override fun toString(): String = "ApiKey(value=<redacted>)"
    }
    data class Bearer(val token: String) : ModelAuth {
        override fun toString(): String = "Bearer(token=<redacted>)"
    }
    data class AwsSigV4(
        val accessKeyId: String,
        val secretAccessKey: String,
        val sessionToken: String? = null,
        /** Blank defers to the configured region, then AWS environment defaults. */
        val region: String = "",
    ) : ModelAuth {
        override fun toString(): String = "AwsSigV4(accessKeyId=<redacted>, secretAccessKey=<redacted>, sessionToken=<redacted>)"
    }
    data class OpenAiCodexOAuth(
        val accessToken: String,
        val accountId: String? = null,
    ) : ModelAuth {
        override fun toString(): String = "OpenAiCodexOAuth(accessToken=<redacted>, accountId=<redacted>)"
    }
    data object None : ModelAuth
}

internal fun resolveBedrockRegion(region: String?, auth: ModelAuth?, env: (String) -> String? = { null }): String {
    val configured = region?.trim()?.ifEmpty { null }
    val signing = (auth as? ModelAuth.AwsSigV4)?.region?.trim()?.ifEmpty { null }
    require(configured == null || signing == null || configured == signing) {
        "Conflicting Bedrock regions in configuration and SigV4 credentials."
    }
    return configured ?: signing
        ?: env("AWS_REGION")?.trim()?.ifEmpty { null }
        ?: env("AWS_DEFAULT_REGION")?.trim()?.ifEmpty { null }
        ?: "us-east-1"
}

/**
 * Unified connection configuration consumed by [ModelClientRegistry] across JVM, Android, and iOS.
 */
data class ModelClientConfig(
    val providerId: String,
    val model: String,
    val api: String? = null,
    val baseUrl: String? = null,
    val region: String? = null,
    val auth: ModelAuth? = null,
    val apiKeyEnv: String? = null,
    val stream: Boolean = true,
    val maxOutputTokens: Int? = null,
    val promptCaching: Boolean? = null,
    val serverSideSearch: Boolean = false,
    val searchCapability: ServerSideSearchCapability? = null,
    val headers: Map<String, String> = emptyMap(),
    val azureApiVersion: String? = null,
    val azureDeployment: String? = null,
    val vertexProject: String? = null,
    val vertexLocation: String? = null,
    val reasoningEffort: String? = null,
) {
    override fun toString(): String =
        "ModelClientConfig(providerId=$providerId, model=$model, api=$api, auth=<redacted>, headers=<redacted>)"

    init {
        require(providerId.isNotBlank()) { "providerId must not be blank." }
        require(model.isNotBlank()) { "model must not be blank." }
        require(maxOutputTokens == null || maxOutputTokens > 0) { "maxOutputTokens must be positive." }
    }
}

/** Resolved endpoint + credentials produced by [ModelClientRegistry.resolve] before constructing a wire client. */
data class ResolvedModelConnection(
    val provider: ModelProviderSpec?,
    val api: String,
    val baseUrl: String,
    val model: String,
    val auth: ModelAuth,
    val headers: Map<String, String>,
    val region: String?,
) {
    override fun toString(): String =
        "ResolvedModelConnection(provider=${provider?.id}, api=$api, model=$model, auth=<redacted>, headers=<redacted>)"
}
