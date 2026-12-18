@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.spi

import cc.noharry.agent.InputOrigin
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelImage
import kotlin.jvm.JvmOverloads

/**
 * Generic tool/catalog provider. MCP is a transport adapter, not a parallel SPI.
 *
 * Implementations may provide local tools or adapt a remote transport.
 * The runtime consumes this contract through a normalized catalog. Mounting paths are
 * owned by the MCP adapter, not this generic contract.
 */
interface ToolProvider {
    /** Stable provider identifier used to build model-visible qualified tool names. */
    val providerId: String

    /**
     * How many calls the runtime may make to this provider at once. The default,
     * [ProviderConcurrencyDeclaration.serialized], makes one call at a time, so a provider that is not thread-safe
     * need not override it; a provider whose calls may overlap declares [ProviderConcurrencyDeclaration.threadSafe] or
     * [ProviderConcurrencyDeclaration.sessionFactory].
     */
        val providerConcurrency: ProviderConcurrencyDeclaration
        get() = ProviderConcurrencyDeclaration.serialized()

    /** Human-readable provider label for catalog listings. */
    val displayName: String
        get() = providerId

    /** Initializes the provider before catalog reads or tool calls. */
    suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult.connected()

    /** Lists currently available tools from this provider. */
    suspend fun listTools(): List<ToolDescriptor>

    /** Lists resources exposed by this provider. */
    suspend fun listResources(): List<ToolResourceDescriptor> = emptyList()

    /** Lists prompts exposed by this provider. */
    suspend fun listPrompts(): List<ToolPromptDescriptor> = emptyList()

    /** Calls an original provider tool name with JSON-object arguments. */
    suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult
}

/**
 * Optional provider identity for environment-level catalog caching.
 *
 * Providers should implement this only when their `initialize()` and `listTools()` results are
 * stable across runs and sessions in the current virtual environment. Include a provider-specific
 * catalog version in this identity if app or server upgrades can change the visible tool set.
 *
 * The registry cache key binds provider class + [ToolProvider.providerId] + this identity, so
 * two implementations that happen to declare the same identity string cannot share catalogs.
 * Live servers whose toolset version is not genuinely available must not implement this.
 */
interface ToolCatalogCacheIdentity {
    val catalogCacheIdentity: String
}

/** Runtime context passed to provider initialization. */
data class ToolInitializeContext(
    /** Public conversation id, or empty for initialization outside a turn. */
    val sessionId: String = "",
    /** Unique execution-attempt id, or empty for initialization outside a turn. */
    val runId: String = "",
    /** Public turn id scoped to [sessionId], or empty outside a turn. */
    val requestId: String = "",
)

/** Provider initialization result. */
data class ToolInitializeResult(
    val status: ToolProviderStatus,
    val message: String? = null,
) {
    companion object {
        /** Convenience connected result. */
        fun connected(message: String? = null): ToolInitializeResult =
            ToolInitializeResult(ToolProviderStatus.CONNECTED, message)

        /** Convenience failed result. */
        fun failed(message: String): ToolInitializeResult =
            ToolInitializeResult(ToolProviderStatus.FAILED, message)
    }
}

/** Runtime-visible provider status. */
enum class ToolProviderStatus {
    INITIALIZING,
    CONNECTED,
    DISCONNECTED,
    FAILED,
}

/**
 * Optional MCP-compatible behavioral hints for a tool ([ToolDescriptor.annotations]).
 *
 * Hints from untrusted MCP servers are advisory only and never weaken safety policy;
 * see [ToolExecutionPolicyResolver] for deterministic policy resolution by trust level.
 */
data class ToolAnnotations(
    val title: String? = null,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
)

/** Tool descriptor returned by a [ToolProvider]. */
data class ToolDescriptor(
    val name: String,
    val description: String = "",
    val inputSchemaJson: String,
    val title: String? = null,
    val effectKind: String = "UNKNOWN",
    val completionImpact: String = "ADVISORY",
    /** Optional exact MCP output JSON Schema; metadata only, never an input parameter. */
    val outputSchemaJson: String? = null,
    /** Optional MCP-compatible behavioral hints for execution policy resolution. */
    val annotations: ToolAnnotations? = null,
    /** Optional parameter alias map (alias -> canonical property name) normalized before validation and approval. */
    val parameterAliases: Map<String, String> = emptyMap(),
)

/** Runtime context passed to tool calls. */
data class ToolCallContext(
    /** Public conversation id ([cc.noharry.agent.session.AgentSession.id]). */
    val sessionId: String,
    /** Unique execution-attempt id; it can change when a public turn is retried after process loss. */
    val runId: String,
    /** Public turn id ([cc.noharry.agent.session.TurnResult.turnId]), scoped to [sessionId]. */
    val requestId: String,
    /**
     * Stable logical operation id for one logical tool call: identical across transport retries
     * of the same call and distinct across separate calls. Empty outside runtime dispatch.
     */
    val operationId: String = "",
    /** Transient input origin for the active turn; never persisted or derived from model arguments. */
    @property:ExperimentalAgentRuntimeApi
    val origin: InputOrigin?,
    /** Executing public turn identifier ([TurnId]) for exact per-turn attribution. */
    @property:ExperimentalAgentRuntimeApi
    val turnId: TurnId? = null,
) {
    @JvmOverloads
    constructor(
        sessionId: String,
        runId: String,
        requestId: String,
        operationId: String = "",
    ) : this(sessionId, runId, requestId, operationId, origin = null, turnId = null)

    constructor(
        sessionId: String,
        runId: String,
        requestId: String,
        operationId: String,
        origin: InputOrigin?,
    ) : this(sessionId, runId, requestId, operationId, origin, turnId = null)
}

/**
 * Authoritative outcome classification reported by a [ToolProvider].
 * Separates tool/provider availability from domain rejections and indeterminate effects.
 */
@ExperimentalAgentRuntimeApi
enum class ToolOutcomeKind {
    /** The provider fulfilled its invocation contract (including reporting a non-zero command exit). */
    COMPLETED,

    /** The provider understood the call and rejected it for a domain or input reason; the tool remains available. */
    DOMAIN_REJECTED,

    /** The final domain effect cannot be determined (e.g. partial write or incomplete rollback); never auto-retry. */
    INDETERMINATE,

    /** The tool or its backing service/transport is unavailable; counts toward the availability circuit breaker. */
    UNAVAILABLE,
}

/** A provider's receipt for an earlier [ToolCallContext.operationId] in the same run. */
@ExperimentalAgentRuntimeApi
data class OperationResolution(
    val operationId: String,
    val success: Boolean,
    val commitStatus: RuntimeCommitStatus,
    val safeCode: String? = null,
)

/** Tool-call result returned by providers. */
data class ToolCallResult(
    val success: Boolean,
    val resultJson: String,
    val retryable: Boolean = false,
    val trace: ToolCallTrace? = null,
    /**
     * Images the model should see with this result, such as a screenshot. They reach
     * the model only when the run accepts image input, and the EventLog keeps them as
     * content-addressed attachments rather than inline text.
     */
    val images: List<ModelImage> = emptyList(),
    /**
     * Optional explicit commit truth reported by the provider. When [RuntimeCommitStatus.UNKNOWN],
     * the runtime preserves the unknown commit state and never blindly retries the call.
     */
    @property:ExperimentalAgentRuntimeApi
    val commitStatus: RuntimeCommitStatus? = null,
    /** Only earlier required operations dispatched to this provider in this run can be reconciled. */
    @property:ExperimentalAgentRuntimeApi
    val reconciledOperations: List<OperationResolution> = emptyList(),
    /**
     * Optional authoritative outcome classification separating provider availability from domain
     * rejections and indeterminate effects. Legacy providers may leave this null.
     */
    @property:ExperimentalAgentRuntimeApi
    val outcomeKind: ToolOutcomeKind? = null,
    /**
     * When true on a standalone tool call from a [ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY]
     * provider, proposes completing the active turn cleanly after kernel interruption, deadline,
     * steer, obligation-reconciliation, and `CompletionHook` checks pass.
     */
    @property:ExperimentalAgentRuntimeApi
    val proposeTurnCompletion: Boolean = false,
    /** Optional proposed final turn response paired with [proposeTurnCompletion]. */
    @property:ExperimentalAgentRuntimeApi
    val proposedCompletionText: String? = null,
) {
    constructor(
        success: Boolean,
        resultJson: String,
        retryable: Boolean = false,
        trace: ToolCallTrace? = null,
        images: List<ModelImage> = emptyList(),
        commitStatus: RuntimeCommitStatus?,
        reconciledOperations: List<OperationResolution>,
        outcomeKind: ToolOutcomeKind?,
    ) : this(
        success, resultJson, retryable, trace, images, commitStatus, reconciledOperations, outcomeKind,
        proposeTurnCompletion = false, proposedCompletionText = null,
    )

    constructor(
        success: Boolean,
        resultJson: String,
        retryable: Boolean = false,
        trace: ToolCallTrace? = null,
        images: List<ModelImage> = emptyList(),
        commitStatus: RuntimeCommitStatus?,
        reconciledOperations: List<OperationResolution>,
    ) : this(
        success, resultJson, retryable, trace, images, commitStatus, reconciledOperations,
        outcomeKind = null, proposeTurnCompletion = false, proposedCompletionText = null,
    )

    constructor(
        success: Boolean,
        resultJson: String,
        retryable: Boolean = false,
        trace: ToolCallTrace? = null,
        images: List<ModelImage> = emptyList(),
        commitStatus: RuntimeCommitStatus?,
    ) : this(
        success, resultJson, retryable, trace, images, commitStatus, emptyList(),
        outcomeKind = null, proposeTurnCompletion = false, proposedCompletionText = null,
    )

    constructor(
        success: Boolean,
        resultJson: String,
        retryable: Boolean = false,
        trace: ToolCallTrace? = null,
        images: List<ModelImage> = emptyList(),
    ) : this(
        success, resultJson, retryable, trace, images, commitStatus = null, reconciledOperations = emptyList(),
        outcomeKind = null, proposeTurnCompletion = false, proposedCompletionText = null,
    )
}

/** Optional debug trace metadata for fixture and sample providers. */
data class ToolCallTrace(
    val validationOk: Boolean,
    val validationCode: String? = null,
    val validationMessage: String? = null,
    val validationSchemaPath: String? = null,
)

/** Resource descriptor for progressive resource browsing. */
data class ToolResourceDescriptor(
    val uri: String,
    val name: String? = null,
    val description: String? = null,
)

/** Prompt descriptor for progressive prompt browsing. */
data class ToolPromptDescriptor(
    val name: String,
    val description: String? = null,
)
