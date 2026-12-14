package cc.noharry.agent.spi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolExecutionPolicyResolverTest {
    private fun descriptor(
        effectKind: String = "UNKNOWN",
        annotations: ToolAnnotations? = null,
    ): ToolDescriptor = ToolDescriptor(
        name = "sample_tool",
        inputSchemaJson = "{}",
        effectKind = effectKind,
        annotations = annotations,
    )

    @Test
    fun toolAnnotationsDefaultsAndDescriptorAttachment() {
        val empty = ToolAnnotations()
        assertNull(empty.title)
        assertNull(empty.readOnlyHint)
        assertNull(empty.destructiveHint)
        assertNull(empty.idempotentHint)
        assertNull(empty.openWorldHint)
        assertNull(ToolDescriptor(name = "t", inputSchemaJson = "{}").annotations)

        val defaultPolicy = EffectiveToolExecutionPolicy(
            effectKind = RuntimeEffectKind.UNKNOWN,
            requiresApproval = true,
            parallelReadOnlySafe = false,
            flushBeforeCall = true,
            retryableOnTransportLoss = false,
        )
        assertEquals(ToolExecutionTrustLevel.UNTRUSTED_MCP, defaultPolicy.trustLevel)
        assertNull(defaultPolicy.schemaDigest)
    }

    @Test
    fun untrustedMcpNeverGetsSilentReadOnlyOrIdempotentBypass() {
        val claimedSafe = descriptor(
            effectKind = "READ_ONLY",
            annotations = ToolAnnotations(
                readOnlyHint = true,
                destructiveHint = false,
                idempotentHint = true,
                openWorldHint = false,
            ),
        )
        val policy = ToolExecutionPolicyResolver.resolve(
            descriptor = claimedSafe,
            trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
            schemaDigest = "digest-1",
        )
        assertEquals(RuntimeEffectKind.UNKNOWN, policy.effectKind)
        assertTrue(policy.requiresApproval)
        assertFalse(policy.parallelReadOnlySafe)
        assertTrue(policy.flushBeforeCall)
        assertFalse(policy.retryableOnTransportLoss)
        assertEquals(ToolExecutionTrustLevel.UNTRUSTED_MCP, policy.trustLevel)
        assertEquals("digest-1", policy.schemaDigest)
    }

    @Test
    fun untrustedMcpPreservesStricterMutatingDestructiveAndControlDeclarations() {
        val destructive = ToolExecutionPolicyResolver.resolve(
            descriptor = descriptor(annotations = ToolAnnotations(destructiveHint = true, readOnlyHint = true)),
            trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
        )
        assertEquals(RuntimeEffectKind.MUTATING, destructive.effectKind)
        assertTrue(destructive.requiresApproval)
        assertTrue(destructive.flushBeforeCall)
        assertFalse(destructive.retryableOnTransportLoss)

        val control = ToolExecutionPolicyResolver.resolve(
            descriptor = descriptor(effectKind = "CONTROL"),
            trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP,
        )
        assertEquals(RuntimeEffectKind.CONTROL, control.effectKind)
        assertTrue(control.requiresApproval)
        assertTrue(control.flushBeforeCall)
        assertFalse(control.parallelReadOnlySafe)
        assertFalse(control.retryableOnTransportLoss)
    }

    @Test
    fun trustedReadOnlyClosedWorldNonDestructiveIsSafeAndParallelizable() {
        for (trust in listOf(ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY, ToolExecutionTrustLevel.TRUSTED_MCP)) {
            val byEffect = ToolExecutionPolicyResolver.resolve(descriptor(effectKind = "READ_ONLY"), trust)
            val byHint = ToolExecutionPolicyResolver.resolve(
                descriptor(annotations = ToolAnnotations(readOnlyHint = true)),
                trust,
            )
            for (policy in listOf(byEffect, byHint)) {
                assertEquals(RuntimeEffectKind.READ_ONLY, policy.effectKind)
                assertFalse(policy.requiresApproval)
                assertTrue(policy.parallelReadOnlySafe)
                assertFalse(policy.flushBeforeCall)
                assertTrue(policy.retryableOnTransportLoss)
                assertEquals(trust, policy.trustLevel)
            }
        }
    }

    @Test
    fun destructiveAndOpenWorldAlwaysRequireApprovalFlushAndNoRetry() {
        val destructive = descriptor(
            effectKind = "READ_ONLY",
            annotations = ToolAnnotations(readOnlyHint = true, destructiveHint = true, idempotentHint = true),
        )
        val openWorld = descriptor(
            effectKind = "READ_ONLY",
            annotations = ToolAnnotations(readOnlyHint = true, openWorldHint = true, idempotentHint = true),
        )
        for (trust in ToolExecutionTrustLevel.entries) {
            val dPolicy = ToolExecutionPolicyResolver.resolve(destructive, trust)
            assertEquals(RuntimeEffectKind.MUTATING, dPolicy.effectKind)
            assertTrue(dPolicy.requiresApproval)
            assertFalse(dPolicy.parallelReadOnlySafe)
            assertTrue(dPolicy.flushBeforeCall)
            assertFalse(dPolicy.retryableOnTransportLoss)

            val oPolicy = ToolExecutionPolicyResolver.resolve(openWorld, trust)
            assertTrue(oPolicy.requiresApproval)
            assertFalse(oPolicy.parallelReadOnlySafe)
            assertTrue(oPolicy.flushBeforeCall)
            assertFalse(oPolicy.retryableOnTransportLoss)
        }
    }

    @Test
    fun trustedIdempotentMutatingAllowsTransportRetryWhileKeepingFlush() {
        val idempotentMutating = descriptor(
            effectKind = "MUTATING",
            annotations = ToolAnnotations(idempotentHint = true),
        )
        val firstParty = ToolExecutionPolicyResolver.resolve(
            idempotentMutating,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
        )
        assertEquals(RuntimeEffectKind.MUTATING, firstParty.effectKind)
        assertFalse(firstParty.requiresApproval)
        assertFalse(firstParty.parallelReadOnlySafe)
        assertTrue(firstParty.flushBeforeCall)
        assertTrue(firstParty.retryableOnTransportLoss)

        val trustedMcp = ToolExecutionPolicyResolver.resolve(
            idempotentMutating,
            ToolExecutionTrustLevel.TRUSTED_MCP,
        )
        assertEquals(RuntimeEffectKind.MUTATING, trustedMcp.effectKind)
        assertTrue(trustedMcp.requiresApproval)
        assertFalse(trustedMcp.parallelReadOnlySafe)
        assertTrue(trustedMcp.flushBeforeCall)
        assertTrue(trustedMcp.retryableOnTransportLoss)
    }

    @Test
    fun contradictoryAndUnknownEffectDeclarationsFailSafe() {
        val mutatingWithReadOnlyHint = ToolExecutionPolicyResolver.resolve(
            descriptor(effectKind = "MUTATING", annotations = ToolAnnotations(readOnlyHint = true)),
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
        )
        assertEquals(RuntimeEffectKind.MUTATING, mutatingWithReadOnlyHint.effectKind)
        assertFalse(mutatingWithReadOnlyHint.parallelReadOnlySafe)
        assertTrue(mutatingWithReadOnlyHint.flushBeforeCall)
        assertFalse(mutatingWithReadOnlyHint.retryableOnTransportLoss)

        val readOnlyWithFalseHint = ToolExecutionPolicyResolver.resolve(
            descriptor(effectKind = "READ_ONLY", annotations = ToolAnnotations(readOnlyHint = false)),
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
        )
        assertEquals(RuntimeEffectKind.MUTATING, readOnlyWithFalseHint.effectKind)
        assertFalse(readOnlyWithFalseHint.parallelReadOnlySafe)
        assertTrue(readOnlyWithFalseHint.flushBeforeCall)

        val bogusEffect = ToolExecutionPolicyResolver.resolve(
            descriptor(effectKind = "BOGUS"),
            ToolExecutionTrustLevel.TRUSTED_MCP,
        )
        assertEquals(RuntimeEffectKind.UNKNOWN, bogusEffect.effectKind)
        assertTrue(bogusEffect.requiresApproval)
        assertTrue(bogusEffect.flushBeforeCall)
        assertFalse(bogusEffect.retryableOnTransportLoss)
    }
}
