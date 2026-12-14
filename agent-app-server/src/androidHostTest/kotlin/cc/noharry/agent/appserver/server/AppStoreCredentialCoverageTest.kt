@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.console.noopDiagnostics
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.runtime.appWorkspaceRoot
import cc.noharry.agent.appserver.runtime.buildRuntime
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AppStoreCredentialCoverageTest {
    @Test fun pluginFactsRedactAllConfiguredKeysAfterTurnCloseAndRotation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val profile = saveProfile(app).activeProfile
        val store = AppConversationStores.forContext(app)
        val image = AtomicReference(IMAGE_KEY)
        val voice = AtomicReference(VOICE_KEY)
        val imageLease = PluginLogBindings.register(app) { listOf(image.get()) }
        val voiceLease = PluginLogBindings.register(app) { listOf(voice.get()) }
        val scope = CoroutineScope(Dispatchers.Default)
        val facts = ServerPluginFacts("fixture", scope) { store }
        try {
            store.open()
            runTurns(app, store, 1)
            val initial = listOf(MODEL_KEY, IMAGE_KEY, VOICE_KEY)
            assertEquals(List(3) { "[redacted]" }, writeFact(facts, store, "initial", initial))

            val rotated = listOf(MODEL_ROTATED, IMAGE_ROTATED, VOICE_ROTATED)
            ProviderConfig.saveProfileOverride(app, profile, MODEL_ROTATED, profile.model, profile.baseUrl)
            image.set(IMAGE_ROTATED)
            voice.set(VOICE_ROTATED)
            awaitPublishedCredentials(store, rotated)
            assertEquals(List(3) { "[redacted]" }, writeFact(facts, store, "rotated", rotated))
            assertEquals(listOf("[redacted]"), writeFact(facts, store, "old-model", listOf(MODEL_KEY)))
        } finally {
            facts.close()
            scope.cancel()
            voiceLease.close()
            imageLease.close()
            AppServerTesting.reset()
        }
    }

    @Test fun storeKeepsOneRegistrationPerSupplierAcrossTurnsAndReleasesThem() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        saveProfile(app)
        val store = AppConversationStores.forContext(app)
        val image = { listOf(IMAGE_KEY) }
        val imageLease = PluginLogBindings.register(app, image)
        val duplicate = PluginLogBindings.register(app, image)
        val voiceLease = PluginLogBindings.register(app) { listOf(VOICE_KEY) }
        try {
            store.open()
            val sources = registeredSources(store)
            val before = sources.size
            runTurns(app, store, 12)
            assertEquals("Configured suppliers before any turn", 3, before)
            assertEquals("Configured suppliers after twelve turns", 3, sources.size)
            duplicate.close()
            assertEquals("A second owner keeps the same supplier", 3, sources.size)
            imageLease.close()
            assertEquals("Stopping the image source keeps its registration", 3, sources.size)
            PluginLogBindings.register(app, image).use {
                assertEquals("Restarting the same source reuses its registration", 3, sources.size)
            }
            AppConversationStores.close(app)
            assertTrue("Closing the store removes its registrations", sources.isEmpty())
        } finally {
            voiceLease.close()
            duplicate.close()
            imageLease.close()
            AppServerTesting.reset()
        }
    }

    @Test fun aStoppedPluginKeyIsRedactedInOutOfTurnWrites() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = AppConversationStores.forContext(app)
        try {
            store.open()
            PluginLogBindings.register(app) { listOf(IMAGE_KEY) }.close()
            assertRedactedWrites(store, listOf(IMAGE_KEY))
        } finally {
            AppServerTesting.reset()
        }
    }

    @Test fun oldAndNewProfileKeysAreRedactedInOutOfTurnWrites() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val profile = saveProfile(app).activeProfile
        val store = AppConversationStores.forContext(app)
        try {
            store.open()
            ProviderConfig.saveProfileOverride(app, profile, MODEL_ROTATED, profile.model, profile.baseUrl)
            awaitPublishedCredentials(store, listOf(MODEL_ROTATED))
            assertRedactedWrites(store, listOf(MODEL_KEY, MODEL_ROTATED))
        } finally {
            AppServerTesting.reset()
        }
    }

    private suspend fun assertRedactedWrites(store: AppConversations, keys: List<String>) {
        val scope = CoroutineScope(Dispatchers.Default)
        val facts = ServerPluginFacts("fixture", scope) { store }
        try {
            val fact = writeFact(facts, store, "out-of-turn", keys)
            val request = keys.joinToString(" ")
            assertEquals(TurnStatus.COMPLETED, store.record("recorded", RecordedTurn(request, "answer", "fixture")).status)
            val message = store.query(SessionEventQuery("recorded")).mapNotNull { it.payload as? SessionEventPayload.UserMessage }.single()
            val expected = List(keys.size) { "[redacted]" }
            assertEquals(listOf(expected.joinToString(" "), expected.joinToString(" ")), listOf(fact.joinToString(" "), message.text))
        } finally {
            facts.close()
            scope.cancel()
        }
    }

    private suspend fun runTurns(app: Context, store: AppConversations, count: Int) {
        val config = ProviderConfig.load(app)
        repeat(count) { index ->
            val runtime = buildRuntime(app, config, config.activeProfile, false, true, appWorkspaceRoot(app), store.root,
                "", null, noopDiagnostics(app), emptyList(), carried = emptySet())
            try {
                val thread = if (index == 0) runtime.startThread() else runtime.resumeThread(store.listThreads().single().id)
                assertEquals(TurnStatus.COMPLETED, thread.run("fixture request").status)
            } finally { runtime.closeAndJoin() }
        }
    }

    private suspend fun writeFact(facts: ServerPluginFacts, store: AppConversations, kind: String, values: List<String>): List<String> {
        facts.append(null, kind, buildJsonObject { values.forEachIndexed { index, value -> put("value$index", value) } }, null)
        val body = (store.hostLog.events().last().payload as SessionEventPayload.Fact).body as SessionJson.Object
        return body.values.values.map { (it as SessionJson.Text).value }
    }

    private suspend fun awaitPublishedCredentials(store: AppConversations, values: List<String>) = withTimeout(5_000) {
        do {
            val view = store.publicView()
            val visible = values.any { view(it) == it }
            if (visible) delay(10)
        } while (visible)
    }

    private fun registeredSources(store: AppConversations): Collection<*> =
        store.field("runtime").field("logs").field("logs").field("secrets").field("sources") as Collection<*>

    private fun Any.field(name: String): Any =
        checkNotNull(javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this))

    private fun saveProfile(app: Context) = ProviderConfig.saveNewProfile(app, "Credential fixture", ModelProvider.OPENAI,
        ProviderEndpoint.CHAT_COMPLETIONS, MODEL_KEY, "fixture", "https://example.test/v1")

    private companion object {
        const val MODEL_KEY = "fixture-model-credential-01"
        const val MODEL_ROTATED = "fixture-model-credential-02"
        const val IMAGE_KEY = "fixture-image-credential-01"
        const val IMAGE_ROTATED = "fixture-image-credential-02"
        const val VOICE_KEY = "fixture-voice-credential-01"
        const val VOICE_ROTATED = "fixture-voice-credential-02"
    }
}
