package cc.noharry.agent.appserver.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One feed generation can publish only while its store and child scope still own the coordinator. */
internal class SessionFeedBinding(
    private val fields: SessionFields,
    private val source: AppConversations,
    private val owner: Job,
    private val generation: Long,
) {
    private fun current() = owner.isActive && fields.generation.get() == generation && fields.conversations === source

    /** Called under the coordinator's lock before admission may create or replace its owner. */
    fun requireCurrentOwner() {
        if (!current() || fields.scope?.coroutineContext?.get(Job) !== owner) {
            throw CancellationException("The conversation owner was replaced.")
        }
    }

    suspend fun publish(id: String, page: PublicTranscriptPage, state: TranscriptState): PublicTranscriptPage {
        val cache = fields.store?.takeIf { current() } ?: throw CancellationException("The conversation owner was replaced.")
        // A change in this conversation reads this one alone: the cost of a turn does not grow with the list.
        cache.refreshOne(id)
        return synchronized(fields) {
            if (!current() || fields.isDeleted(id)) throw CancellationException("The conversation is no longer loaded.")
            val transcript = fields.transcripts.of(id, fields.activeSessionId)
            val reconciled = transcript?.reconcilePublic(page, state) ?: page
            fields.pages[id] = reconciled
            fields.list = cache.list()
            fields.changed()
            reconciled
        }
    }

    private fun showList() = synchronized(fields) {
        if (!current()) return@synchronized
        fields.list = fields.store?.list() ?: ConversationList()
        fields.changed()
    }

    fun failed(id: String, error: Throwable) = synchronized(fields) {
        if (!current() || error is CancellationException) return@synchronized
        fields.transcripts.of(id, fields.activeSessionId)?.appendError("Conversation", error.message ?: "Could not read the conversation log.")
        fields.changed()
    }

    /**
     * The open conversation first, so it is usable at once; then every other one, newest first, the list shown again
     * after each step while it fills ([ConversationInputsCache.loading]). A list the store cannot give now (it would not
     * open: a full disk after a kill) is read again by itself, after a wait that grows, until it is read.
     */
    suspend fun initialize(ready: suspend () -> Unit) = coroutineScope {
        if (!current()) return@coroutineScope
        // The list fills beside the open conversation's readying, not after it (P7): the first rows do not wait for it.
        launch { loadList() }
        try {
            val view = source.publicView()
            synchronized(fields) {
                if (!current()) return@coroutineScope
                fields.publicText = view
            }
            fields.store?.refreshOne(fields.activeSessionId)
            showList()
            // Admission checks this binding again under the coordinator lock before it can change ownership.
            if (!current()) return@coroutineScope
            ready()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            synchronized(fields) {
                if (!current()) return@coroutineScope
                fields.transcript.appendError("Conversation", error.message ?: "Could not open the conversation log.")
                fields.changed()
            }
        }
    }

    private suspend fun loadList() {
        var wait = RETRY_FIRST_MS
        while (current()) {
            val loaded = try {
                fields.store?.refresh(fields.activeSessionId, progress = ::showList)
                true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                android.util.Log.w("AppServer", "The conversation list could not be read; it is read again in $wait ms.", failure)
                false
            }
            showList()
            if (loaded) return
            delay(wait)
            wait = (wait * 2).coerceAtMost(RETRY_MAX_MS)
        }
    }

    private companion object {
        const val RETRY_FIRST_MS = 1_000L
        const val RETRY_MAX_MS = 30_000L
    }
}
