package cc.noharry.agent.appserver

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.android.AndroidKeystoreKek
import cc.noharry.agent.appserver.android.SafWorkspaceBridge
import cc.noharry.agent.appserver.android.TurnForegroundController
import cc.noharry.agent.appserver.android.WorkManagerWakeup
import cc.noharry.agent.appserver.models.ModelsPlugin
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Unit tests for the lean Android production lifecycle shell (`androidMain <= 1,500` LOC). */
@RunWith(RobolectricTestRunner::class)
class AndroidHostLifecycleTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun bootReceiverDispatchesClockChangesOnly() {
        BootReceiver.clearClockListeners()
        var ticks = 0
        BootReceiver.registerClockListener { ticks += 1 }
        val receiver = BootReceiver()
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(0, ticks)
        receiver.onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        receiver.onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(2, ticks)
        BootReceiver.follow(app, wanted = true)
        BootReceiver.follow(app, wanted = false)
        BootReceiver.clearClockListeners()
    }

    @Test
    fun pluginDiscoveryInstantiatesManifestPluginsAndSkipsInvalidOrIgnored() {
        val bundle = Bundle().apply {
            putString(ModelsPlugin::class.java.name, PluginDiscovery.MANIFEST_VALUE)
            putString("java.lang.String", PluginDiscovery.MANIFEST_VALUE)
            putString("cc.noharry.missing.NoSuchPlugin", PluginDiscovery.MANIFEST_VALUE)
            putString("other.Key", "not-a-plugin")
        }
        val discovered = PluginDiscovery.declared(bundle, app.classLoader)
        assertEquals(listOf(ModelsPlugin.pluginId), discovered.map { it.pluginId })
    }

    @Test
    fun androidKeystoreKekWrapsUnwrapsAndRejectsTampering() {
        val kek = AndroidKeystoreKek(keyAlias = "test-kek", allowTestFallback = true)
        val secret = "sk-test-1234567890".encodeToByteArray()
        val aad = "profile:default".encodeToByteArray()
        val wrapped = kek.wrap(secret, aad)
        assertArrayEquals(secret, kek.unwrap(wrapped, aad))

        val tampered = wrapped.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertTrue(runCatching { kek.unwrap(tampered, aad) }.isFailure)
        assertTrue(runCatching { kek.unwrap(wrapped, "profile:other".encodeToByteArray()) }.isFailure)

        val strict = AndroidKeystoreKek(keyAlias = "strict-kek", allowTestFallback = false)
        assertTrue(runCatching { strict.wrap(secret) }.isFailure)
    }

    @Test
    fun safWorkspaceBridgePersistsAndClearsTreeUri() {
        SafWorkspaceBridge.clearWorkspace(app)
        assertNull(SafWorkspaceBridge.selectedWorkspace(app))
        assertFalse(SafWorkspaceBridge.selectionState(app).safEnabled)

        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments")
        SafWorkspaceBridge.saveWorkspace(app, uri)
        val saved = SafWorkspaceBridge.selectedWorkspace(app)
        assertNotNull(saved)
        assertEquals(uri, saved?.uri)
        assertTrue(SafWorkspaceBridge.selectionState(app).safEnabled)

        SafWorkspaceBridge.clearWorkspace(app)
        assertNull(SafWorkspaceBridge.selectedWorkspace(app))
    }

    @Test
    fun turnForegroundControllerTracksActiveTurnsAndNotifications() = runBlocking {
        val observed = mutableListOf<Int>()
        val controller = TurnForegroundController(app) { count, notification ->
            observed += count
            assertNotNull(notification)
        }
        val sid = SessionId("s-fg")
        val tid = TurnId("t-fg")
        controller.beforeTurn(sid, tid, interactive = true)
        assertEquals(1, controller.activeTurnCount())
        controller.afterTurn(sid, tid, TurnStatus.COMPLETED)
        assertEquals(0, controller.activeTurnCount())
        assertEquals(listOf(1, 0), observed)
    }

    @Test
    fun workManagerWakeupSubmitsIngressAndDrainsBeforeBackgroundRelease() = runBlocking {
        AppServerTesting.reset()
        val host = AndroidAppServerHost.install(
            context = app,
            clientFactory = WireModelClientFactory { EchoClient },
            profileName = "lifecycle-test-${System.nanoTime()}",
            discoverManifestPlugins = false,
        )
        try {
            host.start()
            val session = host.server.runtime.createSession(SessionOptions(title = "Wakeup"))
            val sid = session.id
            val tid = TreeId(sid.value)
            val commit = WorkManagerWakeup.submitWakeup(
                host = host,
                operationId = OperationId("op-wm-1"),
                deliveryId = DeliveryId("del-wm-1"),
                source = "workmanager",
                targetTreeId = tid,
                targetSessionId = sid,
                kind = "scheduled",
                payloadJson = """{"ping":true}""",
            )
            assertTrue(commit is CommitResult.Committed)
            val delivered = WorkManagerWakeup.drainDeliveriesOnce(host) { _, _, targetSid, _, payload, now ->
                listOf(PendingEvent(StreamId.forSession(targetSid), "ext.wm.ping", payload, recordedAtEpochMillis = now))
            }
            assertEquals(1, delivered)
            assertTrue(host.prepareForBackground(2_000L))
            host.resumeFromBackground()
        } finally {
            AppServerTesting.reset()
            host.profileDir.deleteRecursively()
        }
    }

    private object EchoClient : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.TextDelta("ok"))
            emit(ModelEvent.Completed)
        }
    }
}
