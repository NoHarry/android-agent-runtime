package cc.noharry.agent.appserver.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelSelectParams
import cc.noharry.agent.appserver.protocol.ProviderCreateParams
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderModelsParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.RuntimeSession
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ProviderModelSelectionTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.Main)
    private lateinit var client: ServerClient

    @Before fun start() {
        AppServerTesting.reset()
        AppServer.install(app, AppServerConfig(name = "picker"))
        client = ServerClient(AppServer.connect(app), ClientInfo("picker"), scope = scope)
        onMain { client.connect() }
    }

    @After fun stop() {
        try {
            if (::client.isInitialized) onMain { RuntimeSession.stopAllRuns().join(); client.close() }
        } finally {
            scope.cancel()
            AppServerTesting.reset()
        }
    }

    @Test fun inactiveCatalogEditsSurviveReloadAndDeletionWithoutSwitchingProfiles() = onMain {
        val cloud = create("cloud", "retired")
        val missing = create("missing", "other", key = "")
        val active = create("active", "shared")
        val kept = listOf("shared", "next")
        client.request(SettingsRequests.PROVIDER_SAVE_MODELS, ProviderModelsParams(cloud, kept))
        client.request(SettingsRequests.CONFIG_RELOAD, Empty)
        val editor = client.state.first { state ->
            state.configEditor.profileOptions.any { it.id == cloud.profileId && it.models == kept }
        }.configEditor
        val profiles = editor.profileOptions.associateBy { it.id }
        assertEquals(active.profileId, editor.profileId)
        assertEquals(listOf("shared"), editor.modelOptions)
        assertTrue(profiles.getValue(active.profileId).ready)
        assertTrue(profiles.getValue(cloud.profileId).ready)
        assertEquals("shared", profiles.getValue(cloud.profileId).model)
        assertFalse(profiles.getValue(missing.profileId).ready)
        assertEquals(listOf("other"), profiles.getValue(missing.profileId).models)

        client.request(SettingsRequests.PROVIDER_SAVE_MODELS, ProviderModelsParams(active, emptyList()))
        client.request(SettingsRequests.CONFIG_RELOAD, Empty)
        val cleared = client.state.first { it.configEditor.model.isEmpty() }.configEditor
        assertTrue(cleared.modelOptions.isEmpty())
        assertFalse(cleared.profileOptions.single { it.selected }.ready)
        client.request(SettingsRequests.PROVIDER_DELETE, IdParams(cloud.profileId))
        val after = client.state.first { state -> state.configEditor.profileOptions.none { it.id == cloud.profileId } }
        assertEquals(active.profileId, after.configEditor.profileId)
    }

    @Test fun modelSelectPublishesOnlyTheFinalPairEvenWhenNamesCoincide() = onMain {
        val target = create("target", "old")
        val models = listOf("old", "gpt-5")
        client.request(SettingsRequests.PROVIDER_SAVE_MODELS, ProviderModelsParams(target, models))
        val original = create("original", "gpt-5")
        val published = mutableListOf<ProviderEditState>()
        val detach = RuntimeSession.attach(app) { published += it.configEditor }
        try {
            client.request(SettingsRequests.MODEL_SELECT, ModelSelectParams(profileId = target.profileId, model = "gpt-5"))
            val selected = client.state.first { it.configEditor.profileId == target.profileId }.configEditor
            assertEquals("gpt-5", selected.model)
            assertEquals(listOf("gpt-5", "old"), selected.modelOptions)
            assertTrue(selected.variantOptions.isNotEmpty())
            assertEquals(listOf("gpt-5"), published.filter { it.profileId == target.profileId }.map { it.model }.distinct())
            assertEquals(target.profileId, ProviderConfig.load(app).activeProfileId)
            client.request(SettingsRequests.MODEL_SELECT, ModelSelectParams(profileId = original.profileId, model = "gpt-5"))
            val back = client.state.first { it.configEditor.profileId == original.profileId }.configEditor
            assertEquals(listOf("gpt-5"), back.modelOptions)
        } finally {
            detach()
        }
    }

    private suspend fun create(label: String, model: String, key: String = "fixture"): ProviderEditState {
        val params = ProviderCreateParams(label, ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, key, model, "https://$label.test/v1")
        val created = client.request(SettingsRequests.PROVIDER_CREATE, params)
        return client.state.first { it.configEditor.profileId == created.profileId }.configEditor
    }

    private fun <T> onMain(block: suspend () -> T): T {
        val running = scope.async { block() }
        val until = System.currentTimeMillis() + 20_000L
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        check(running.isCompleted) { "Timed out waiting for the model state" }
        return runBlocking { running.await() }
    }
}
