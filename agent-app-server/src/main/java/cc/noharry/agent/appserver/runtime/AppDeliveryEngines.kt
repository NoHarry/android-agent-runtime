package cc.noharry.agent.appserver.runtime

import android.content.Context
import cc.noharry.agent.appserver.session.AppConversations
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.DeliveryJournal
import cc.noharry.agent.appserver.session.appConversationRoot
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal data class AppDeliveryEngine(val journal: DeliveryJournal, val queue: DeliveryQueue)

/** One admission owner per root. A clear closes this gate before draining workers or deleting the database. */
internal object AppDeliveryEngines {
    private val lock = Any()
    private val engines = HashMap<String, AppDeliveryEngine>()
    private val clearing = HashSet<String>()

    fun forContext(context: Context, create: (DeliveryJournal) -> DeliveryQueue): AppDeliveryEngine {
        val app = context.applicationContext
        return forRoot(appConversationRoot(app), { AppConversationStores.forContext(app) }, create)
    }

    fun forRoot(root: File, store: () -> AppConversations, create: (DeliveryJournal) -> DeliveryQueue): AppDeliveryEngine = synchronized(lock) {
        val key = root.absolutePath
        check(key !in clearing) { "The conversation store is being cleared." }
        engines.getOrPut(key) { DeliveryJournal(store).let { AppDeliveryEngine(it, create(it)) } }
    }

    suspend fun closeForClear(root: File) = withContext(NonCancellable) {
        val owned = synchronized(lock) { clearing += root.absolutePath; engines.remove(root.absolutePath) }
        owned?.queue?.closeAndJoin()
    }

    fun reopen(root: File) { synchronized(lock) { clearing -= root.absolutePath } }

    fun forgetObserver(owner: Any) {
        val live = synchronized(lock) { engines.values.toList() }
        live.forEach { it.queue.forgetObserver(owner) }
    }

    /** The store reset subsequently closes SDK registrations; callbacks are invalidated before that starts. */
    fun resetForTests() {
        val old = synchronized(lock) { engines.values.toList().also { engines.clear(); clearing.clear() } }
        old.forEach { it.queue.invalidate() }
    }
}
