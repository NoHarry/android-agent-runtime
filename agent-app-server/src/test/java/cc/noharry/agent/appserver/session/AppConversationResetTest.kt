@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.appserver.skills.AppSubagents
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AppConversationResetTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test(timeout = 60_000) fun resetDrainsAnInitializerThatAttachedTheNewGlobalChildOwnerAfterAnEarlierForget() = runBlocking(Dispatchers.IO) {
        val app: Application = ApplicationProvider.getApplicationContext()
        AppSubagents.forgetAndJoin()
        val seed = AgentRuntimeBuilder.create().storage(appConversationRoot(app)).buildStore()
        seed.startThread(ThreadOptions(threadId = "old-root-thread")).record(RecordedTurn("before", "kept", "fixture"))
        seed.closeAndJoin()
        AppConversationStores.beginInstallation(app)
        val old = AppConversationStores.forContext(app)
        try {
            old.begin()
            // The original reset order forgot children first, then released this initializer's installation gate.
            AppSubagents.forgetAndJoin()
            AppConversationStores.finishInstallation(app)
            old.open() // proves that the new global instance attached the old nonempty root before reset's drain.
            AppConversationStores.resetForTests()
            val next = AgentRuntimeBuilder.create().storage(temporary.newFolder()).subagents(AppSubagents.instance).buildStore()
            try {
                assertEquals("new-root-thread", next.startThread(ThreadOptions(threadId = "new-root-thread")).id)
            } finally { next.closeAndJoin() }
        } finally {
            AppConversationStores.finishInstallation(app)
            AppConversationStores.resetForTests()
            AppSubagents.forgetAndJoin()
        }
    }
}
