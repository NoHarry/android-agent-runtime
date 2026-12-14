package cc.noharry.agent.spi

/**
 * Trust level assigned by the host to a tool provider when resolving execution policy.
 *
 * - [TRUSTED_FIRST_PARTY]: host-owned or first-party runtime tools whose declared effect kind and
 *   annotations are trusted.
 * - [TRUSTED_MCP]: an external MCP server explicitly trusted by the host for read-only and
 *   idempotency hints.
 * - [UNTRUSTED_MCP]: default for external MCP servers; self-declared safety hints never bypass
 *   approval, durability flushes, or retry guards.
 */
enum class ToolExecutionTrustLevel {
    TRUSTED_FIRST_PARTY,
    TRUSTED_MCP,
    UNTRUSTED_MCP,
}

/**
 * Resolved, deterministic execution policy for a single tool descriptor under a host trust level.
 */
@ExperimentalAgentRuntimeApi
data class EffectiveToolExecutionPolicy(
    val effectKind: RuntimeEffectKind,
    val requiresApproval: Boolean,
    val parallelReadOnlySafe: Boolean,
    val flushBeforeCall: Boolean,
    val retryableOnTransportLoss: Boolean,
    val trustLevel: ToolExecutionTrustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
    val schemaDigest: String? = null,
)

/**
 * Pure deterministic policy resolver mapping a [ToolDescriptor] and [ToolExecutionTrustLevel] to an
 * [EffectiveToolExecutionPolicy].
 *
 * Resolution rules:
 * 1. **Untrusted MCP (`UNTRUSTED_MCP`)**: never receives a silent read-only or idempotent bypass.
 *    Always yields `requiresApproval = true`, `parallelReadOnlySafe = false`, `flushBeforeCall = true`,
 *    and `retryableOnTransportLoss = false`. Stricter declarations (`destructiveHint == true`,
 *    `readOnlyHint == false`, `MUTATING`, `CONTROL`) are preserved; read-only claims degrade to `UNKNOWN`.
 * 2. **Destructive or open-world (`destructiveHint == true || openWorldHint == true`)**: across all
 *    trust levels, always yields `requiresApproval = true`, `parallelReadOnlySafe = false`,
 *    `flushBeforeCall = true` (F3 durability flush), and `retryableOnTransportLoss = false`, even when
 *    `readOnlyHint == true` or `idempotentHint == true`. Destructive tools always resolve to `MUTATING`.
 * 3. **Trusted read-only safe (`TRUSTED_FIRST_PARTY` / `TRUSTED_MCP`, non-destructive, closed-world)**:
 *    effective `READ_ONLY` tools yield `requiresApproval = false`, `parallelReadOnlySafe = true`,
 *    `flushBeforeCall = false`, and `retryableOnTransportLoss = true`. Contradictory declarations
 *    (`effectKind = "MUTATING"` or `readOnlyHint == false`) fail safe to `MUTATING`.
 * 4. **Trusted idempotent (`TRUSTED_FIRST_PARTY` / `TRUSTED_MCP`, non-destructive, closed-world)**:
 *    tools with `idempotentHint == true` yield `retryableOnTransportLoss = true` while retaining
 *    `flushBeforeCall = true` and `parallelReadOnlySafe = false` when non-read-only (and
 *    `requiresApproval = true` for `TRUSTED_MCP` non-read-only tools).
 */
@ExperimentalAgentRuntimeApi
object ToolExecutionPolicyResolver {
    fun resolve(
        descriptor: ToolDescriptor,
        trustLevel: ToolExecutionTrustLevel,
        schemaDigest: String? = null,
    ): EffectiveToolExecutionPolicy {
        val declaredEffect = parseEffectKind(descriptor.effectKind)
        val annotations = descriptor.annotations
        val isDestructive = annotations?.destructiveHint == true
        val isOpenWorld = annotations?.openWorldHint == true
        val isExplicitlyNotReadOnly = annotations?.readOnlyHint == false
        val isReadOnlyHint = annotations?.readOnlyHint == true
        val isIdempotent = annotations?.idempotentHint == true

        if (trustLevel == ToolExecutionTrustLevel.UNTRUSTED_MCP) {
            return EffectiveToolExecutionPolicy(
                effectKind = untrustedEffectKind(declaredEffect, isDestructive, isExplicitlyNotReadOnly),
                requiresApproval = true,
                parallelReadOnlySafe = false,
                flushBeforeCall = true,
                retryableOnTransportLoss = false,
                trustLevel = trustLevel,
                schemaDigest = schemaDigest,
            )
        }

        val effectKind = trustedEffectKind(declaredEffect, isDestructive, isExplicitlyNotReadOnly, isReadOnlyHint)
        val highRisk = isDestructive || isOpenWorld
        val readOnlySafe = !highRisk && effectKind == RuntimeEffectKind.READ_ONLY
        val requiresApproval = highRisk ||
            (trustLevel == ToolExecutionTrustLevel.TRUSTED_MCP && !readOnlySafe)
        val flushBeforeCall = highRisk || effectKind != RuntimeEffectKind.READ_ONLY
        val retryableOnTransportLoss = !highRisk && (readOnlySafe || isIdempotent)

        return EffectiveToolExecutionPolicy(
            effectKind = effectKind,
            requiresApproval = requiresApproval,
            parallelReadOnlySafe = readOnlySafe,
            flushBeforeCall = flushBeforeCall,
            retryableOnTransportLoss = retryableOnTransportLoss,
            trustLevel = trustLevel,
            schemaDigest = schemaDigest,
        )
    }

    private fun untrustedEffectKind(
        declared: RuntimeEffectKind,
        isDestructive: Boolean,
        isExplicitlyNotReadOnly: Boolean,
    ): RuntimeEffectKind = when {
        isDestructive || declared == RuntimeEffectKind.MUTATING || isExplicitlyNotReadOnly ->
            RuntimeEffectKind.MUTATING
        declared == RuntimeEffectKind.CONTROL -> RuntimeEffectKind.CONTROL
        else -> RuntimeEffectKind.UNKNOWN
    }

    private fun trustedEffectKind(
        declared: RuntimeEffectKind,
        isDestructive: Boolean,
        isExplicitlyNotReadOnly: Boolean,
        isReadOnlyHint: Boolean,
    ): RuntimeEffectKind = when {
        isDestructive || declared == RuntimeEffectKind.MUTATING || isExplicitlyNotReadOnly ->
            RuntimeEffectKind.MUTATING
        declared == RuntimeEffectKind.CONTROL -> RuntimeEffectKind.CONTROL
        declared == RuntimeEffectKind.READ_ONLY || isReadOnlyHint -> RuntimeEffectKind.READ_ONLY
        else -> RuntimeEffectKind.UNKNOWN
    }

    private fun parseEffectKind(raw: String): RuntimeEffectKind {
        val normalized = raw.trim().uppercase()
        return RuntimeEffectKind.entries.firstOrNull { it.name == normalized } ?: RuntimeEffectKind.UNKNOWN
    }
}
