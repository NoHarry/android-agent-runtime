package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.PackageProblem
import cc.noharry.agent.appserver.protocol.PackageRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class CorePluginHostTest {
    private val clockKey = serviceKey<String>("core.clock")
    private val intKey = serviceKey<Int>("core.count")

    @Test
    fun serviceKeyValidatesIdentityAndTypeSafety() {
        val registry = ServiceRegistry()
        registry.register(clockKey, "utc")
        registry.register(intKey, 42)
        assertEquals("utc", registry.service(clockKey))
        assertEquals(42, registry.service(intKey))
        assertEquals(setOf(clockKey, intKey), registry.keys())
        assertEquals("utc", registry.unregister(clockKey))
        assertNull(registry.service(clockKey))
        assertFailsWith<IllegalArgumentException> { serviceKey<String>("  ") }
        assertFailsWith<IllegalStateException> { intKey.cast("not-an-int") }
    }

    @Test
    fun pluginRegistryAndCorePluginHostManageDependenciesServicesAndLifecycle() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val log = mutableListOf<String>()
        lateinit var childCtx: CorePluginContext
        val base = object : CoreAppServerPlugin {
            override val id = "base"
            override fun apply(ctx: CorePluginContext) {
                log += "start base"
                ctx.provide(clockKey, "v1")
                ctx.offer("base-feature")
                ctx.onStop { log += "stop base" }
            }
        }
        val child = object : CoreAppServerPlugin {
            override val id = "child"
            override val needs = setOf("base")
            override fun apply(ctx: CorePluginContext) {
                childCtx = ctx
                log += "start child:${ctx.service(clockKey)}"
                ctx.onStop { log += "stop child" }
            }
        }
        val registry = PluginRegistry.of(child, base)
        val host = CorePluginHost(platform(dispatcher), plugins = registry.all())
        host.startAll()

        assertEquals(listOf("start base", "start child:v1"), log)
        assertEquals(PluginState.RUNNING, host.stateOf("base"))
        assertEquals(PluginState.RUNNING, host.stateOf("child"))
        assertEquals("v1", host.service(clockKey))
        assertEquals(setOf("base-feature"), host.additions.offers)

        host.setEnabled("base", false)
        assertEquals(listOf("stop child", "stop base"), log.drop(2))
        assertFalse(childCtx.scope.isActive)
        assertNull(host.service(clockKey))
        assertEquals(PluginState.STOPPED, host.stateOf("base"))

        host.setEnabled("base", true)
        assertEquals(listOf("start base", "start child:v1"), log.drop(4))
        assertEquals(PluginState.RUNNING, host.stateOf("child"))
        host.close()
    }

    @Test
    fun dynamicAddReplaceRemoveAndFailureIsolationWorkAcrossPlatforms() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val brokenOptional = failingPlugin("optional-broken")
        val missingNeeds = object : CoreAppServerPlugin {
            override val id = "discovered-orphan"
            override val needs = setOf("nonexistent")
            override fun apply(ctx: CorePluginContext) = Unit
        }
        val healthy = servicePlugin("healthy", required = true) { it.provide(clockKey, "healthy-v1") }
        val host = CorePluginHost(platform(dispatcher), listOf(brokenOptional, healthy), discovered = listOf(missingNeeds))
        host.startAll()

        assertEquals(PluginState.FAILED, host.stateOf("optional-broken"))
        assertEquals(PluginState.RUNNING, host.stateOf("healthy"))
        assertEquals(PluginState.LEFT_OUT, host.stateOf("discovered-orphan"))
        assertEquals(PackageRefusal(PackageProblem.NEEDS_MISSING, "nonexistent"), host.views().single { it.id == "discovered-orphan" }.problem)
        assertFailsWith<IllegalArgumentException> { host.remove("healthy") }

        host.add(servicePlugin("dyn") { it.provide(intKey, 7) })
        assertEquals(7, host.service(intKey))
        host.replace(servicePlugin("dyn") { it.provide(intKey, 99) })
        assertEquals(99, host.service(intKey))
        host.remove("dyn")
        assertNull(host.service(intKey))
        assertNull(host.stateOf("dyn"))
        host.close()
    }

    @Test
    fun startAllRollsBackPreviouslyStartedPluginsWhenRequiredPluginFails() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val events = mutableListOf<String>()
        val jobCancelled = CompletableDeferred<Unit>()
        lateinit var firstCtx: CorePluginContext
        lateinit var secondCtx: CorePluginContext
        val first = object : CoreAppServerPlugin {
            override val id = "first"
            override fun apply(ctx: CorePluginContext) {
                firstCtx = ctx
                events += "start:first"
                ctx.offer("first-offer")
                ctx.scope.launch {
                    try { awaitCancellation() } finally { jobCancelled.complete(Unit) }
                }
                ctx.onStop { events += "stop:first" }
            }
        }
        val second = object : CoreAppServerPlugin {
            override val id = "second"
            override val needs = setOf("first")
            override fun apply(ctx: CorePluginContext) {
                secondCtx = ctx
                events += "start:second"
                ctx.onStop { events += "stop:second" }
            }
        }
        val failingRequired = object : CoreAppServerPlugin {
            override val id = "required-fail"
            override val required = true
            override fun apply(ctx: CorePluginContext) {
                events += "start:required-fail"
                ctx.onStop { events += "stop:required-fail" }
                error("boom")
            }
        }
        val host = CorePluginHost(platform(dispatcher), listOf(first, second, failingRequired))
        val thrown = assertFailsWith<IllegalStateException> { host.startAll() }
        assertEquals("boom", thrown.message)
        assertEquals(listOf("start:first", "start:second", "start:required-fail", "stop:required-fail", "stop:second", "stop:first"), events)
        assertFalse(firstCtx.scope.isActive)
        assertFalse(secondCtx.scope.isActive)
        assertTrue(jobCancelled.isCompleted)
        assertTrue(host.additions.offers.isEmpty())
        assertEquals(PluginState.FAILED, host.stateOf("required-fail"))
        assertTrue(host.views().none { it.running })
    }

    @Test
    fun clearDataRunsActiveAndDisabledClearersAndReportsFailures() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val switches = InMemoryPluginSwitches().apply { set("disabled-p", false) }
        val calls = mutableListOf<String>()
        val activeOk = object : CoreAppServerPlugin {
            override val id = "active-ok"
            override fun apply(ctx: CorePluginContext) {
                ctx.onClearData { calls += "active:${it.also}"; true }
            }
        }
        val activeFail = object : CoreAppServerPlugin {
            override val id = "active-fail"
            override fun apply(ctx: CorePluginContext) {
                ctx.onClearData { calls += "fail"; error("disk locked") }
            }
        }
        val disabled = object : CoreAppServerPlugin {
            override val id = "disabled-p"
            override fun apply(ctx: CorePluginContext) = Unit
            override fun clearWhileOff(platform: AppServerPlatform, clearing: DataClearing): Boolean {
                calls += "disabled:${clearing.alsoClears("disabled-p")}"
                return true
            }
        }
        val host = CorePluginHost(platform(dispatcher), listOf(activeOk, activeFail, disabled), store = switches)
        host.startAll()
        val result = host.clearData(DataClearing(sessionId = null, also = setOf("disabled-p")))
        assertFalse(result)
        assertEquals(listOf("active:[disabled-p]", "fail", "disabled:true"), calls)
        host.close()
    }

    private fun failingPlugin(id: String) = object : CoreAppServerPlugin {
        override val id = id
        override fun apply(ctx: CorePluginContext) = error("$id exploded")
    }

    private fun servicePlugin(id: String, required: Boolean = false, onApply: (CorePluginContext) -> Unit) = object : CoreAppServerPlugin {
        override val id = id
        override val required = required
        override fun apply(ctx: CorePluginContext) = onApply(ctx)
    }

    private fun platform(dispatcher: CoroutineDispatcher): AppServerPlatform = object : AppServerPlatform {
        override val storageRootPath: String = "/tmp/plugins"
        override val workspaceRootPath: String = "/tmp/plugins/ws"
        override val mainDispatcher: CoroutineDispatcher = dispatcher
        override val ioDispatcher: CoroutineDispatcher = dispatcher
    }
}
