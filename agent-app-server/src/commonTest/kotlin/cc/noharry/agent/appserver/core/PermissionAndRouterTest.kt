package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginKernel
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.rpc.ExtensionRpcContext
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.appserver.rpc.ExtensionRpcRouter
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.store.CommitResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PermissionAndRouterTest {
    @Test
    fun fiveWayPermissionMatrixIsStrictlyMonotoneAndFailClosed() {
        val l1Strict = ProfilePermissionPolicy(
            maxApprovalPolicy = ApprovalPolicy.ASK,
            shellEnabled = false,
            fileEditEnabled = true,
            sandboxMode = SandboxMode.STRICT,
        )
        val l2Wide = ConnectionCeiling(
            interactive = true,
            maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
            shellEnabled = true,
            fileEditEnabled = true,
            sandboxMode = SandboxMode.OFF,
            allowedDomains = setOf("workspace", "net"),
        )
        val l3Session = SessionPermissionPolicy(
            approvalPolicy = ApprovalPolicy.APPROVE_ALL,
            allowedDomains = setOf("workspace"),
        )
        val l4Turn = TurnPermissionPolicy(approvalPolicy = ApprovalPolicy.APPROVE_ALL, interactive = true)

        val eff = PermissionIntersector.intersect(l1Strict, l2Wide, l3Session, l4Turn)
        assertEquals(ApprovalPolicy.ASK, eff.approvalPolicy)
        assertFalse(eff.shellEnabled)
        assertEquals(SandboxMode.STRICT, eff.sandboxMode)
        assertEquals(setOf("workspace"), eff.allowedDomains)

        // Shell disabled denies even read-only shell tool.
        val shellDeny = assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(eff, ToolPermissionContext("exec", RuntimeEffectKind.READ_ONLY, requiresShell = true)),
        )
        assertEquals(PermissionIntersector.CODE_SHELL_DISABLED, shellDeny.code)

        // Outside intersected domain denies fail-closed.
        val domDeny = assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(eff, ToolPermissionContext("fetch", RuntimeEffectKind.READ_ONLY, domain = "net")),
        )
        assertEquals(PermissionIntersector.CODE_DOMAIN_NOT_ALLOWED, domDeny.code)
    }

    @Test
    fun askBeforeActionUntrustedAndSubagentFailClosedRulesHold() {
        val permissive = PermissionIntersector.intersect(
            ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
            ConnectionCeiling(interactive = true, maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
        )
        // askBeforeAction always prompts even under APPROVE_ALL + remembered.
        val askBefore = assertIs<ToolPermissionDecision.RequireApproval>(
            PermissionIntersector.evaluateTool(
                permissive,
                ToolPermissionContext("danger", RuntimeEffectKind.MUTATING, askBeforeAction = true, alreadyRememberedInSession = true),
            ),
        )
        assertTrue(askBefore.alwaysAsk)

        // Untrusted package forces ask even for READ_ONLY under APPROVE_ALL.
        val untrusted = assertIs<ToolPermissionDecision.RequireApproval>(
            PermissionIntersector.evaluateTool(permissive, ToolPermissionContext("ext", RuntimeEffectKind.READ_ONLY, untrustedPackage = true)),
        )
        assertTrue(untrusted.alwaysAsk)

        // Subagent cannot prompt interactively -> INTERACTION_UNAVAILABLE.
        val subagentPolicy = PermissionIntersector.intersect(
            ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
            ConnectionCeiling(interactive = true),
            turn = TurnPermissionPolicy(isSubagent = true),
        )
        val subDeny = assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(subagentPolicy, ToolPermissionContext("edit", RuntimeEffectKind.MUTATING)),
        )
        assertEquals(PermissionIntersector.CODE_INTERACTION_UNAVAILABLE, subDeny.code)

        // DENY_ALL blocks even askBeforeAction.
        val denyAll = PermissionIntersector.intersect(ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.DENY_ALL))
        assertIs<ToolPermissionDecision.Deny>(
            PermissionIntersector.evaluateTool(denyAll, ToolPermissionContext("danger", RuntimeEffectKind.MUTATING, askBeforeAction = true)),
        )
    }

    @Test
    fun validateNoWideningRejectsAnyPolicyRelaxation() {
        val base = ProfilePermissionPolicy(
            maxApprovalPolicy = ApprovalPolicy.ASK,
            shellEnabled = false,
            fileEditEnabled = false,
            sandboxMode = SandboxMode.STRICT,
            allowUnsignedPackages = false,
        )
        assertNull(PermissionIntersector.validateNoWidening(base, base.copy(maxApprovalPolicy = ApprovalPolicy.DENY_ALL)))
        assertNotNull(PermissionIntersector.validateNoWidening(base, base.copy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL)))
        assertNotNull(PermissionIntersector.validateNoWidening(base, base.copy(shellEnabled = true)))
        assertNotNull(PermissionIntersector.validateNoWidening(base, base.copy(fileEditEnabled = true)))
        assertNotNull(PermissionIntersector.validateNoWidening(base, base.copy(sandboxMode = SandboxMode.AUTO)))
        assertNotNull(PermissionIntersector.validateNoWidening(base, base.copy(allowUnsignedPackages = true)))
    }

    @Test
    fun extensionRouterAndPluginKernelEnforceBoundariesAndSigning() = runTest {
        val router = ExtensionRpcRouter()
        val bridge = object : PluginRuntimeBridge {
            override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                CommitResult.StoreBusy
        }
        val kernel = PluginKernel(router, bridge)

        // Unsigned plugin blocked when allowUnsignedPackages = false.
        val unsignedPlugin = object : AppServerPlugin {
            override val pluginId = "unsigned-p"
            override val isSigned = false
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) = Unit
        }
        assertFalse(kernel.install(unsignedPlugin, ProfilePermissionPolicy(allowUnsignedPackages = false)))

        // Reserved core method cannot be hijacked.
        assertFailsWith<IllegalArgumentException> {
            router.register(ExtensionRoute("turn/start", "bad-plugin", handler = ExtensionRpcHandler { _, _ -> null }))
        }

        // Signed trusted plugin registers dynamic route + feature flag + hook cleanly.
        val checkpointPlugin = object : AppServerPlugin {
            override val pluginId = "checkpoints"
            override val trustedPublisher = "first-party"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                registrar.addFeatureFlag("checkpoints")
                registrar.addCompletionHook(CompletionHook { CompletionDecision.Allow })
                registrar.addExtensionRoute(
                    ExtensionRoute("checkpoint/list", pluginId, requiresInteractive = true) { _, _ -> JsonPrimitive("ok") },
                )
            }
        }
        assertTrue(kernel.install(checkpointPlugin, ProfilePermissionPolicy(trustedPluginPublishers = setOf("first-party"))))
        assertTrue("checkpoints" in kernel.snapshot().featureFlags)

        // Non-interactive client rejected on interactive-only extension route.
        assertFailsWith<JsonRpcException> {
            router.dispatch("checkpoint/list", null, ExtensionRpcContext("c1", "checkpoint/list", ConnectionCeiling(interactive = false), null))
        }
        val (handled, res) = router.dispatch("checkpoint/list", null, ExtensionRpcContext("c2", "checkpoint/list", ConnectionCeiling(interactive = true), null))
        assertTrue(handled)
        assertEquals(JsonPrimitive("ok"), res)
    }
}
