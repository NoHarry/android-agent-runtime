package cc.noharry.agent.appserver.runtime

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.evidence.appDiagnostics
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.model.runHostedSearchValidation
import cc.noharry.agent.appserver.model.toBooleanOverride
import cc.noharry.agent.appserver.model.writeHostedSearchValidationEvidence
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.server.ServerFaults
import cc.noharry.agent.appserver.session.AppConversationStores
import cc.noharry.agent.appserver.session.TranscriptStore
import cc.noharry.agent.appserver.server.DataClearing
import cc.noharry.agent.appserver.session.SessionDeletionResult
import cc.noharry.agent.appserver.session.deleteRuntimeSession
import cc.noharry.agent.appserver.trajectory.TrajectoryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DEFAULT_HOSTED_SEARCH_VALIDATION_PROMPT =
    "Use hosted web search. Find the Model Context Protocol specification's home page. Return the page title and one cited URL."

private const val VOICE_HOOK_TIMEOUT_MS = 500L
private val voiceHookBusy = java.util.concurrent.atomic.AtomicBoolean(false)
private val voiceHookExecutor = java.util.concurrent.Executors.newCachedThreadPool { task ->
    Thread(task, "app-server-voice-hook").apply { isDaemon = true }
}

/**
 * Isolates the peripheral voice event hook from the turn event loop (D8): catches any non-fatal [Throwable]
 * and bounds wait time to [VOICE_HOOK_TIMEOUT_MS], dropping events while a previous hook is still wedged.
 */
internal fun invokeVoiceHookBounded(block: () -> Unit) {
    if (!voiceHookBusy.compareAndSet(false, true)) {
        Log.w("AppServer", "voice speak skipped because previous voice hook is still busy")
        return
    }
    invokeBoundedOnVoicePool("voice speak", voiceHookBusy, block)
}

/**
 * Isolates a per-run [RunAnnouncer] callback (`textAnnouncer` creation or `observe`) from the turn event loop (D8):
 * runs off the loop with [VOICE_HOOK_TIMEOUT_MS] timeout and catches non-fatal [Throwable]s so a stuck announcer
 * cannot stall or fail a turn.
 */
internal fun <T> invokeTextAnnouncerBounded(
    label: String,
    busy: java.util.concurrent.atomic.AtomicBoolean,
    block: () -> T,
): T? {
    if (!busy.compareAndSet(false, true)) {
        Log.w("AppServer", "$label skipped because previous announcer call is still busy")
        return null
    }
    return invokeBoundedOnVoicePool(label, busy, block)
}

private fun <T> invokeBoundedOnVoicePool(
    label: String,
    busy: java.util.concurrent.atomic.AtomicBoolean,
    block: () -> T,
): T? {
    val future = try {
        voiceHookExecutor.submit<T> {
            try { block() } finally { busy.set(false) }
        }
    } catch (rejected: Throwable) {
        busy.set(false)
        if (rejected is VirtualMachineError) throw rejected
        Log.w("AppServer", "$label dispatch failed", rejected)
        return null
    }
    return try {
        future.get(VOICE_HOOK_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
        future.cancel(true)
        Log.w("AppServer", "$label timed out after ${VOICE_HOOK_TIMEOUT_MS}ms")
        null
    } catch (_: InterruptedException) {
        future.cancel(true)
        Thread.currentThread().interrupt()
        null
    } catch (exec: java.util.concurrent.ExecutionException) {
        val cause = exec.cause ?: exec
        if (cause is VirtualMachineError) throw cause
        Log.w("AppServer", "$label failed", cause)
        null
    } catch (failure: Throwable) {
        if (failure is VirtualMachineError) throw failure
        Log.w("AppServer", "$label failed", failure)
        null
    }
}

internal fun finishClearRuntimeDataOutcome(
    refusedForUnstoppedWriter: Boolean,
    stagingFailure: PreserveStagingResult.Failed?,
    pluginsCleared: Boolean,
    result: RuntimeDataCleanupResult?,
    transcript: TranscriptStore,
    setStatus: (String) -> Unit,
    resetSession: () -> Unit,
    notifyChanged: () -> Unit,
    onDone: (Boolean) -> Unit,
) {
    if (refusedForUnstoppedWriter) {
        onDone(false)
        setStatus("Clear aborted: a run did not stop")
        transcript.appendStatus("Clear runtime data aborted: a run did not confirm cancellation, so nothing was deleted. Retry.")
        notifyChanged()
        return
    }
    if (stagingFailure != null) {
        // Storage that would not take the export answers the clear with its own error, which a client words (M2).
        val storage = stagingFailure.storage
        if (!storage) onDone(false)
        setStatus("Clear aborted: preserved data could not be saved")
        transcript.appendStatus(
            "Clear runtime data aborted: preserved plugin data could not be exported (${stagingFailure.reason}), so nothing was deleted. Retry.",
        )
        notifyChanged()
        if (storage) throw if (ServerFaults.isStorage(stagingFailure.cause)) stagingFailure.cause else ServerFaults.noSpace(stagingFailure.cause)
        return
    }
    val cleanup = result ?: RuntimeDataCleanupResult(emptyList(), emptyList())
    setStatus(cleanup.summaryLine())
    transcript.appendStatus(
        buildString {
            append(cleanup.summaryLine())
            append(" (sessions, generated images, workspace memory, run evidence, logs, trajectory event log)")
            if (cleanup.failedPaths.isNotEmpty()) {
                append("; failed: ")
                append(cleanup.failedPaths.joinToString())
            }
        },
    )
    resetSession()
    notifyChanged()
    onDone(pluginsCleared && cleanup.failedPaths.isEmpty())
}

/** Runs a clear: what it hands its callback, or what it threw (a cancellation or a fatal error goes on up); null if neither. */
internal suspend fun clearOutcome(clear: suspend (onDone: (Boolean) -> Unit) -> Unit): Result<Boolean>? {
    var completed: Boolean? = null
    return try {
        clear { completed = it }
        completed?.let { Result.success(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (ServerFaults.isFatal(failure)) throw failure
        Result.failure(failure)
    }
}

/** A clear no one waits for that failed is reported, not dropped. */
internal fun reportClear(failure: Throwable) = ServerFaults.report("Clear runtime data", failure)

/** Restores the delivery queue after a clear; when that fails, says so and leaves it to the queue's restore that retries. */
internal suspend fun restoreOrRetry(restore: suspend () -> Unit, retry: suspend () -> Unit) {
    try {
        restore()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        if (ServerFaults.isFatal(failure)) throw failure
        ServerFaults.report("Restoring deliveries after the clear", failure)
        retry()
    }
}

/** Shows a background failure on the conversation on screen as an error row; a storage failure's starts with its code. */
internal fun failureShower(scope: CoroutineScope, transcript: TranscriptStore, notifyChanged: () -> Unit): (String, Throwable, Boolean) -> Unit =
    { where, error, fromPlugin ->
        scope.launch {
            try {
                if (ServerFaults.isStorage(error)) {
                    // A plugin's once per turn on screen: a full disk fails each plugin's work at a turn's end alike (N4).
                    // The server's own failures each show (P4): a send that fails before its turn starts has no other row.
                    if (fromPlugin && transcript.showsStorageFailureInCurrentTurn()) return@launch
                    transcript.appendError(ServerFaults.STORAGE_CODE, "$where: the device's storage would not take the write.")
                } else {
                    transcript.appendError(where, error.message ?: error.javaClass.simpleName)
                }
                notifyChanged()
            } catch (failure: Exception) {
                Log.w("AppServer", "A failure could not be shown: $failure")
            }
        }
    }

/**
 * The blank conversation after a clear, through [ready]. The data is gone whatever happens here: one the storage cannot
 * take now (a full disk the deletion did not free enough of) is logged and made at its next use, and the clear goes on
 * to say what it did instead of failing after deleting everything. Only logged: the feed bound for the clear readies
 * the same conversation and shows that failure itself, once (P10).
 */
internal suspend fun readyAfterClear(ready: suspend () -> Unit) {
    try {
        ready()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        cc.noharry.agent.appserver.server.ServerFaults.logOnly("Opening a conversation after the clear", failure)
    }
}

@OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
internal fun launchPruneSessions(
    scope: CoroutineScope,
    appContext: Context,
    /** The visible conversations known to have no turn: only these are judged as abandoned drafts. */
    drafts: Set<String>,
    protectedIds: () -> Set<String>,
    /** Fences app writes while the draft's log deletion is in progress. */
    markDraftDeleting: (String) -> Unit = {},
    draftDeleted: (String) -> Unit = {},
    draftDeleteFailed: (String) -> Unit = {},
    /** Deletes the draft's side data after its log is gone. */
    deleteSession: suspend (id: String) -> Unit,
    onPruned: () -> Unit,
): Job {
    val protected = protectedIds()
    return scope.launch {
        val store = AppConversationStores.forContext(appContext)
        val deliveryProtected = runCatching { store.pendingDeliveryThreads() }.getOrDefault(emptySet())
        val stale = if (drafts.isEmpty()) emptyList()
        else runCatching { store.prunableMaintenanceThreads(protected + deliveryProtected, drafts) }.getOrDefault(emptyList())
        val stillProtected = protectedIds() + runCatching { store.pendingDeliveryThreads() }.getOrDefault(emptySet())
        val targets = stale.distinct().filterNot { it in stillProtected }
        if (targets.isEmpty()) return@launch
        var pruned = 0
        targets.forEach { id ->
            val currentProtected = protectedIds() + runCatching { store.pendingDeliveryThreads() }.getOrDefault(emptySet())
            // A conversation whose log cannot be read now, or not written, is never deleted by maintenance (N1).
            val readable = runCatching { store.logStatus(id) }.getOrNull()?.let { it.exists && it.writable && it.code == null } == true
            if (id in currentProtected || !readable) return@forEach
            // A draft with a racing exchange is kept. Publish the draft deletion before the store permits recreation.
            val gone = runCatching {
                store.deleteThreadIfIdleEmpty(
                    id, onDeleting = { markDraftDeleting(id) }, onDeleted = { draftDeleted(id) },
                    onDeleteFailed = { draftDeleteFailed(id) }, onLateDeleted = { scope.launch { onPruned() } },
                ) { id !in protectedIds() }
            }.getOrDefault(false)
            if (gone) runCatching { deleteSession(id); pruned++ }
        }
        android.util.Log.i("DebugSessions", "pruned $pruned draft(s) (maintenance=${stale.size})")
        if (pruned > 0) onPruned()
    }
}

/**
 * An exchange for [sessionId] that [failure] kept from being recorded, outside the conversation on screen or into one
 * deleted meanwhile: said in the log with its reason, and a storage failure shown (Q8). Nothing when it was recorded.
 */
internal fun reportUnrecorded(sessionId: String, failure: Throwable?) {
    if (failure == null) return
    if (failure is kotlinx.coroutines.CancellationException) throw failure
    if (cc.noharry.agent.appserver.server.ServerFaults.isStorage(failure)) {
        cc.noharry.agent.appserver.server.ServerFaults.report("Recording an exchange in conversation $sessionId", failure, showAll = false)
    } else {
        android.util.Log.w("AppServer", "An exchange for conversation $sessionId was not recorded: ${failure.message}")
    }
}

@OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
internal suspend fun deleteConversationData(
    app: Context,
    id: String,
    repository: TrajectoryRepository,
    deleteActiveSession: suspend (String) -> Boolean,
    deletePersisted: (Context, String) -> Unit,
): SessionDeletionResult =
    deleteRuntimeSession(
        sessionId = id,
        deleteActiveSession = deleteActiveSession,
        dropTrajectory = { repository.dropSession(it); !AppConversationStores.forContext(app).logStatus(it).exists },
        deletePersistedSession = { deletePersisted(app, it) },
        deleteArtifacts = { deleteSessionArtifacts(app, it) },
    )

internal suspend fun deletePrunedDraftData(app: Context, id: String, repository: TrajectoryRepository) {
    repository.dropSession(id, deleteLog = false)
    deleteSessionArtifacts(app, id)
}

/** Generated pictures and plugin artifacts are part of the same cleanup. */
private suspend fun deleteSessionArtifacts(app: Context, id: String): Boolean =
    ArtifactStore.deleteSessionArtifacts(appWorkspaceRoot(app), id) and
        deleteSessionGeneratedImages(app, id) and AppHost.additions.clearData(DataClearing(id))

internal fun launchHostedSearchValidation(
    scope: CoroutineScope,
    appContext: Context,
    rawText: String,
    stream: String?,
    transcript: cc.noharry.agent.appserver.session.TranscriptStore,
    applyLoadedConfig: (ProviderConfig) -> Unit,
    setStatus: (String) -> Unit,
    notifyChanged: () -> Unit,
) {
    scope.launch {
        val activeConfig = withContext(Dispatchers.IO) { ProviderConfig.load(appContext) }.also(applyLoadedConfig)
        val profile = activeConfig.activeProfile
        if (!activeConfig.isReady(profile)) {
            setStatus("Provider configuration incomplete")
            transcript.appendMessage(TranscriptRole.ERROR, activeConfig.missingMessage(appContext, profile))
            notifyChanged()
            return@launch
        }
        val validationStream = stream?.toBooleanOverride() ?: false
        val requestId = RequestIds.next("web-search")
        val diagnostics = appDiagnostics(
            context = appContext,
            requestId = requestId,
            onEntry = transcript::appendDiagnostics,
            onTokenUsage = {},
        )
        diagnostics.recordSessionStart(profile.provider, if (validationStream) "stream" else "non-stream", activeConfig.summary(profile))
        setStatus("Validating web_search")
        transcript.appendRuntime(
            "web_search validation",
            "profile=${profile.displayLabel} capability=${profile.searchCapability} localTools=0 requestId=$requestId",
        )
        notifyChanged()
        val result = withContext(Dispatchers.IO) {
            runHostedSearchValidation(
                requestId = requestId,
                profile = profile,
                config = activeConfig,
                client = activeConfig.client(profile, validationStream, diagnostics),
                prompt = rawText.trim().ifBlank { DEFAULT_HOSTED_SEARCH_VALIDATION_PROMPT },
            )
        }
        val evidence = withContext(Dispatchers.IO) { writeHostedSearchValidationEvidence(appContext, result) }
        setStatus(if (result.passed) "web_search passed" else "web_search failed")
        transcript.appendRuntime(
            "web_search validation result",
            "passed=${result.passed} completed=${result.completed} searchEvents=${result.searchEventCount} " +
                "resultCount=${result.resultCount} toolCalls=${result.toolCallCount}\n${result.response}\n${evidence?.absolutePath.orEmpty()}",
        )
        notifyChanged()
    }
}
