@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import android.content.Context
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.runtime.appTraceRedactor
import cc.noharry.agent.appserver.runtime.looksLikeACredential
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/** Process-owned store runtimes, keyed by root (tests may install several application contexts in one process). */
internal object AppConversationStores {
    private val stores = HashMap<String, AppConversations>()
    private val closingRoots = HashSet<String>()
    private val versions = ConcurrentHashMap<String, MutableStateFlow<Long>>()

    /** A test's storage driver for the stores opened next (one that fails commits, as a full disk does); null in an app. */
    @Volatile internal var storageForTests: cc.noharry.agent.runtime.log.store.LogStorageFactory? = null

    fun storeVersion(context: Context): StateFlow<Long> =
        versions.computeIfAbsent(appConversationRoot(context).path) { MutableStateFlow(0L) }.asStateFlow()

    /** Finishes an interrupted crash-safe clear swap, or removes an unused leftover staging dir. */
    fun recoverClearStagingIfNeeded(context: Context) {
        val root = appConversationRoot(context)
        val staging = appConversationClearStagingRoot(context)
        if (!staging.exists()) return
        val liveDb = File(root, "log.db")
        val stagedDb = File(staging, "log.db")
        if (!liveDb.exists() && stagedDb.isFile) {
            if (root.exists()) root.deleteRecursively()
            if (!staging.renameTo(root)) {
                staging.copyRecursively(root, overwrite = true)
                staging.deleteRecursively()
            }
        } else {
            staging.deleteRecursively()
        }
    }

    /** Kept as lifecycle hooks for server installation; no longer blocks store access during plugin apply(). */
    fun beginInstallation(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    fun finishInstallation(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    fun failInstallation(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") failure: Throwable) = Unit

    fun forContext(context: Context): AppConversations {
        val app = context.applicationContext
        val root = appConversationRoot(app)
        return synchronized(stores) {
            check(root.path !in closingRoots) { "The conversation store is being cleared." }
            stores.getOrPut(root.path) {
                recoverClearStagingIfNeeded(app)
                lateinit var store: AppConversations
                store = AppConversations(
                    root,
                    create = {
                        AgentRuntimeBuilder.create().storage(root).projection(TranscriptProjection).traceRedactor(appTraceRedactor)
                            .apply { storageForTests?.let(::storageDriver) }
                            .buildStore()
                    },
                    prepare = { runtime -> ConversationInputsCache.forContext(app).completeIfEmpty(runtime) },
                    onDraftWrite = { cc.noharry.agent.appserver.runtime.RuntimeSession.draftWritten(app, store, it) },
                    initialize = { runtime ->
                        // Run legacy file cleanup off openRuntime()/lifecycle.withLock so a large pre-0.6 directory
                        // never blocks deliver() inside plugin apply() (S3 + F7 / R5), while store.open() still awaits it.
                        AppLegacyCleanup.clean(app, runtime)
                        // Only the boards of conversations with a child not yet reported, from the stored list rows:
                        // the rest are read when opened, so a start does not load every log (hidden threads included).
                        val pending = runtime.listThreads().filter { it.pendingChildReports > 0 }.map { it.id }
                        if (!store.isClosing) cc.noharry.agent.appserver.skills.AppSubagents.attachAndRefresh(runtime, pending)
                    },
                ).also(cc.noharry.agent.appserver.server.PluginLogBindings::bindStore)
                val knownProfileKeys = linkedSetOf<String>()
                store.registerCredentials {
                    val current = ProviderConfig.load(app).profiles.map { it.apiKey }.filter(::looksLikeACredential)
                    synchronized(knownProfileKeys) {
                        knownProfileKeys += current
                        knownProfileKeys.toList()
                    }
                }
                store
            }
        }
    }

    /** The owner closes before root deletion; existing in-flight operations drain before its lease is released. */
    suspend fun close(context: Context) {
        val root = appConversationRoot(context)
        val owned = synchronized(stores) { closingRoots += root.path; stores.remove(root.path) }
        owned?.closeAndJoin()
    }

    /** Called only after the deletion attempt has finished, while run admission remains closed. */
    fun reopen(context: Context) {
        val path = appConversationRoot(context).path
        synchronized(stores) { closingRoots -= path }
        versions[path]?.let { flow -> flow.value = flow.value + 1L }
    }

    /** Tests install another host in the same process, so no root lease from its predecessor may survive. */
    fun resetForTests() {
        val owned = synchronized(stores) {
            closingRoots += stores.keys
            stores.values.toList().also { stores.clear() }
        }
        try {
            runBlocking {
                owned.forEach { it.closeAndJoin() }
                // Startup may have attached a new global child owner after a caller forgot its predecessor.
                cc.noharry.agent.appserver.skills.AppSubagents.forgetAndJoin()
            }
        } finally {
            storageForTests = null
            synchronized(stores) { closingRoots.clear() }
            versions.values.forEach { flow -> flow.value = flow.value + 1L }
        }
    }
}
