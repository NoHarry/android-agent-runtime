package cc.noharry.agent.appserver.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ModelProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ModelOptionsControllerTest {
    private val local = ProviderProfile("pc-local", "PC", ModelProvider.OPENAI, "", "default", "http://localhost:11434/v1")
    private val remote = local.copy(id = "remote", apiKey = "key", baseUrl = "https://example.test")

    @Test fun onlyNonemptySavedListsForThisConnectionExposeAnInactiveLocalPreset() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = ProviderConfig(emptyMap(), null, emptyList(), listOf(local, remote), remote.id, remote.id, false)
        val options = ModelOptionsController()
        fun ready(): Boolean {
            options.refresh(context, config)
            return config.editState(remote, options).profileOptions.first { it.id == local.id }.ready
        }
        val editor = config.profileEditor(local)
        assertTrue(config.isReady(local))
        assertFalse(ready())
        saveProviderModelList(context, editor.copy(baseUrl = "http://localhost:9876"), listOf("other"))
        assertFalse(ready())
        saveProviderModelList(context, editor, listOf(local.model))
        assertTrue(ready())
        saveProviderModelList(context, editor, emptyList())
        assertFalse(ready())
    }

    @Test fun savedLocalProfileStaysReadyWhenAnotherProfileIsSelected() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ProviderConfig.saveProfileOverride(context, local, "", local.model, local.baseUrl)
        ProviderConfig.saveProfileOverride(context, remote, remote.apiKey, remote.model, remote.baseUrl)
        val config = ProviderConfig.load(context)
        val options = ModelOptionsController().apply { refresh(context, config) }
        val saved = config.profiles.single { it.id.preferenceKey() == local.id.preferenceKey() }
        assertNotEquals(saved.id, config.activeProfileId)
        assertTrue(config.isReady(saved))
        assertTrue(config.editState(config.activeProfile, options).profileOptions.single { it.id == saved.id }.ready)
    }
}
