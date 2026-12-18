package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.appserver.rpc.ExtensionRpcRouter
import cc.noharry.agent.spi.RuntimeEffectKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SwarmAuthorizationTest {
    @Test
    fun explorerPresetIsStrictlyMonotonicAndRejectsProfileEscalation() {
        val hostProfile = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true, sandboxMode = SandboxMode.AUTO)
        val parentCeiling = ConnectionCeiling(interactive = true, maxApprovalPolicy = ApprovalPolicy.ASK, shellEnabled = true, fileEditEnabled = true, sandboxMode = SandboxMode.STRICT, allowedDomains = setOf("workspace", "board"))
        val escalatingProfile = SwarmProfileConstraint(
            allowShell = true, allowFileEdit = true, canSpawn = true,
            allowedDomains = setOf("workspace", "board", "net"),
            allowedTools = setOf("read_file", "write_file", "bash", "post_message"),
        )
        val explorer = SwarmAuthorization.deriveMonotonic(
            profilePolicy = hostProfile, presetName = SwarmAuthorization.PRESET_EXPLORER,
            nowMillis = 1_000L, parentCeiling = parentCeiling, profileConstraint = escalatingProfile,
            lifetimeMillis = 60_000L, perWakeDeadlineMillis = 15_000L, maxWakes = 5,
        )
        assertFalse(explorer.allowShell)
        assertFalse(explorer.allowFileEdit)
        assertFalse(explorer.canSpawn)
        assertEquals(ApprovalMode.ASK, explorer.maxApprovalMode)
        assertEquals(setOf("workspace", "board"), explorer.allowedDomains)
        assertTrue(setOf("bash", "write_file", "swarm_add").all { it in explorer.deniedTools })
        assertEquals(61_000L, explorer.expiresAtEpochMillis)
    }

    @Test
    fun explorerPersistedAuthorizationBlocksWritesAndSpawnsFailClosed() {
        val hostProfile = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true)
        val explorer = SwarmAuthorization.deriveMonotonic(
            profilePolicy = hostProfile, presetName = SwarmAuthorization.PRESET_EXPLORER,
            nowMillis = 1_000L, parentCeiling = ConnectionCeiling(allowedDomains = setOf("workspace", "board")),
        )
        val eff = PermissionIntersector.intersect(hostProfile, explorer.toConnectionCeiling(), turn = explorer.toTurnPolicy())
        assertFalse(eff.interactive)
        assertFalse(eff.shellEnabled)
        assertFalse(eff.fileEditEnabled)
        assertEquals(ToolPermissionDecision.Allow, PermissionIntersector.evaluateTool(eff, ToolPermissionContext("read_file", RuntimeEffectKind.READ_ONLY, domain = "workspace", providerId = "fs")))
        val writeDeny = assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(eff, ToolPermissionContext("write_file", RuntimeEffectKind.MUTATING, domain = "workspace", requiresFileEdit = true, providerId = "fs")),
        )
        assertEquals(PermissionIntersector.CODE_TOOL_NOT_ALLOWED, writeDeny.code)
        val spawnDeny = assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(eff, ToolPermissionContext("swarm_add", RuntimeEffectKind.MUTATING, domain = "board", providerId = "swarm")),
        )
        assertEquals(PermissionIntersector.CODE_TOOL_NOT_ALLOWED, spawnDeny.code)
    }

    @Test
    fun verifierBlocksFileEditsAndNestedWorkerClampsParentBounds() {
        val hostProfile = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL, shellEnabled = true, fileEditEnabled = true)
        val verifier = SwarmAuthorization.deriveMonotonic(hostProfile, SwarmAuthorization.PRESET_VERIFIER, nowMillis = 10_000L)
        assertTrue(verifier.allowShell)
        assertFalse(verifier.allowFileEdit)
        assertFalse(verifier.canSpawn)

        val workerParent = SwarmAuthorization.deriveMonotonic(
            profilePolicy = hostProfile,
            presetName = SwarmAuthorization.PRESET_WORKER,
            nowMillis = 10_000L,
            lifetimeMillis = 20_000L,
            perWakeDeadlineMillis = 8_000L,
            maxWakes = 4,
            maxDepth = 2,
        )
        assertTrue(workerParent.canSpawn)
        assertEquals(1, workerParent.depth)

        val nestedChild = SwarmAuthorization.deriveMonotonic(
            profilePolicy = hostProfile,
            presetName = SwarmAuthorization.PRESET_WORKER,
            nowMillis = 15_000L,
            parentAuth = workerParent,
            lifetimeMillis = 999_000L,
            perWakeDeadlineMillis = 999_000L,
            maxWakes = 100,
            maxDepth = 2,
        )
        assertEquals(2, nestedChild.depth)
        assertFalse(nestedChild.canSpawn)
        assertEquals(30_000L, nestedChild.expiresAtEpochMillis)
        assertEquals(8_000L, nestedChild.perWakeDeadlineMillis)
        assertEquals(4, nestedChild.maxWakes)
    }

    @Test
    fun jsonRoundTripFailClosedDecodingAndWakeBudgetChecks() {
        val auth = SwarmAuthorization(
            preset = SwarmAuthorization.PRESET_WORKER,
            maxApprovalMode = ApprovalMode.APPROVE_ALL,
            allowShell = false,
            allowFileEdit = true,
            allowedTools = setOf("read_file", "edit_file"),
            deniedTools = setOf("bash"),
            perWakeDeadlineMillis = 5_000L,
            expiresAtEpochMillis = 20_000L,
            maxWakes = 2,
        )
        val decoded = SwarmAuthorization.decodeJsonOrNull(auth.encodeJson())
        assertEquals(auth, decoded)
        assertNull(SwarmAuthorization.decodeJsonOrNull(null))
        assertNull(SwarmAuthorization.decodeJsonOrNull(" "))
        assertNull(SwarmAuthorization.decodeJsonOrNull("{not-json"))
        assertNull(SwarmAuthorization.decodeJsonOrNull("""{"schemaVersion":99,"preset":"WORKER"}"""))

        assertNull(auth.validateWake(nowMillis = 10_000L, usedWakeCount = 0))
        assertNull(auth.validateWake(nowMillis = 19_999L, usedWakeCount = 1))
        assertEquals(15_000L, auth.computeWakeDeadlineEpochMillis(10_000L))
        assertEquals(20_000L, auth.computeWakeDeadlineEpochMillis(18_000L))
        assertNotNull(auth.validateWake(nowMillis = 20_000L, usedWakeCount = 0))
        assertNotNull(auth.validateWake(nowMillis = 10_000L, usedWakeCount = 2))
    }

    @Test
    fun providerAndToolAllowDenyPatternsWorkAndSwarmCoreRoutesAreReserved() = runTest {
        val eff = PermissionIntersector.intersect(
            ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
            turn = TurnPermissionPolicy(
                allowedTools = setOf("fs__*", "post_message"),
                deniedTools = setOf("fs__delete_*"),
                deniedProviderIds = setOf("dangerous_mcp"),
            ),
        )
        assertTrue(PermissionIntersector.isProviderPermitted(eff, "fs"))
        assertFalse(PermissionIntersector.isProviderPermitted(eff, "dangerous_mcp"))
        assertTrue(PermissionIntersector.isToolPermitted(eff, "read_file", "fs"))
        assertFalse(PermissionIntersector.isToolPermitted(eff, "delete_file", "fs"))
        assertTrue(PermissionIntersector.isToolPermitted(eff, "post_message", "swarm"))
        assertFalse(PermissionIntersector.isToolPermitted(eff, "swarm_add", "swarm"))

        val router = ExtensionRpcRouter()
        for (reserved in listOf("swarm/status", "swarm/board", "swarm/post", "swarm/close")) {
            assertFailsWith<IllegalArgumentException> {
                router.register(ExtensionRoute(reserved, "plugin-x", handler = ExtensionRpcHandler { _, _ -> null }))
            }
        }
    }
}
