@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session
import cc.noharry.agent.appserver.protocol.isTurnStart
import cc.noharry.agent.appserver.evidence.DiagnosticEntry
import cc.noharry.agent.appserver.evidence.isInternalToolName
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConfirmationStatus
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.ThreadSnapshot
import cc.noharry.agent.appserver.protocol.ToolCallStatus
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.foldedByDefault
import cc.noharry.agent.appserver.runtime.append
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class TranscriptStore(
    internal var currentView: () -> TranscriptView = { TranscriptView(patternView, 0) },
) {
    // Private merge inputs keep the original prefixes for later deltas. Only snapshot() publishes rows.
    private val items = mutableListOf<ConversationItem>()
    private val confirmationItemsByPendingId = mutableMapOf<String, Long>()
    private val sdkItems = mutableMapOf<String, Long>()
    private val sdkSnapshots = mutableMapOf<String, cc.noharry.agent.ThreadItem>()
    private val liveRows = mutableMapOf<Long, cc.noharry.agent.ThreadItem>()
    private val invalidatedItemIds = LinkedHashSet<Long>()
    // Positive ids come from log seqs. An older refresh can arrive even after the removal was published.
    private val tombstones = HashSet<Long>()
    private val foldedItems = mutableMapOf<Long, Boolean>()
    private var currentTurnId: Long = 0
    private var currentSdkTurnId: String? = null
    private val ephemeralAfter = mutableMapOf<Long, Long?>()
    private var metadata: TranscriptState? = null
    private var publicRows = PublicTranscriptRows()
    private var publicPage: PublicTranscriptPage? = null
    internal var hasOlder: Boolean = false
        private set
    private var lastAssistantItemId: Long? = null
    private var lastThinkingItemId: Long? = null

    fun snapshot(): List<ConversationItem> = publicRows.of(items, currentView(), publicPage).also { publicPage = null }

    /** Drains row ids removed by explicit [cc.noharry.agent.ThreadEvent.OutputInvalidated] events since the last publish. */
    internal fun drainInvalidatedItemIds(): Set<Long> {
        if (invalidatedItemIds.isEmpty()) return emptySet()
        return LinkedHashSet(invalidatedItemIds).also { invalidatedItemIds.clear() }
    }

    /** An ephemeral cursor has no log seq; its following durable row marks the same source boundary. */
    internal fun persistentCursor(id: Long): Long? {
        if (id >= 0) return id
        val at = items.indexOfFirst { it.id == id }
        require(at >= 0) { "Unknown transcript cursor." }
        return items.drop(at + 1).firstOrNull { it.id >= 0 }?.id
    }

    /** Trades everything held with [other]: a session's transcript moves between the screen's and a background one. */
    internal fun swapContents(other: TranscriptStore) {
        swapList(items, other.items)
        swapMap(confirmationItemsByPendingId, other.confirmationItemsByPendingId)
        swapMap(foldedItems, other.foldedItems)
        swapMap(sdkItems, other.sdkItems)
        swapMap(sdkSnapshots, other.sdkSnapshots)
        swapMap(liveRows, other.liveRows)
        swapSet(invalidatedItemIds, other.invalidatedItemIds)
        swapSet(tombstones, other.tombstones)
        currentTurnId = other.currentTurnId.also { other.currentTurnId = currentTurnId }
        currentSdkTurnId = other.currentSdkTurnId.also { other.currentSdkTurnId = currentSdkTurnId }
        hasOlder = other.hasOlder.also { other.hasOlder = hasOlder }
        swapMap(ephemeralAfter, other.ephemeralAfter)
        metadata = other.metadata.also { other.metadata = metadata }
        publicRows = other.publicRows.also { other.publicRows = publicRows }
        publicPage = other.publicPage.also { other.publicPage = publicPage }
        currentView = other.currentView.also { other.currentView = currentView }
        lastAssistantItemId = other.lastAssistantItemId.also { other.lastAssistantItemId = lastAssistantItemId }
        lastThinkingItemId = other.lastThinkingItemId.also { other.lastThinkingItemId = lastThinkingItemId }
    }

    /** Whether an approval waits here under [pendingId]. */
    internal fun waitsFor(pendingId: String): Boolean =
        items.any { it is ConversationItem.ConfirmationItem && it.pendingId == pendingId && it.status == ConfirmationStatus.PENDING }

    internal fun replaceAll(restored: List<ConversationItem>, sameSession: Boolean = false) {
        publicRows = PublicTranscriptRows()
        publicPage = null
        metadata = null
        items.clear()
        if (!sameSession) {
            invalidatedItemIds.clear()
            tombstones.clear()
        }
        items += withoutInvalidated(restored)
        sdkItems.clear()
        sdkSnapshots.clear()
        liveRows.clear()
        currentTurnId = items.lastOrNull { it.isTurnStart }?.id ?: 0L
        currentSdkTurnId = items.lastOrNull { it.isTurnStart }?.turnId
        ephemeralAfter.clear()
        hasOlder = false
        lastAssistantItemId = null
        lastThinkingItemId = null
        confirmationItemsByPendingId.clear()
    }

    /** Replace the rebuildable window while retaining unsaved deltas and anchored ephemeral rows. */
    internal fun reconcile(snapshot: ThreadSnapshot, state: TranscriptState, view: ((String) -> String)? = null) {
        if (view != null) currentView = { TranscriptView(view, 0) }
        publicPage = null
        reconcileWindow(snapshot, state)
    }

    /** The page cached for later selection must exclude the same invalidated rows as the live window. */
    internal fun reconcilePublic(page: PublicTranscriptPage, state: TranscriptState): PublicTranscriptPage {
        val filtered = reconcileWindow(page.snapshot, state)
        val kept = if (filtered === page.snapshot) page else PublicTranscriptPage(filtered, page.view)
        publicPage = kept
        return kept
    }

    private fun withoutInvalidated(rows: List<ConversationItem>): List<ConversationItem> =
        if (tombstones.isEmpty() || rows.none { it.id in tombstones }) rows else rows.filterNot { it.id in tombstones }

    private fun reconcileWindow(snapshot: ThreadSnapshot, state: TranscriptState): ThreadSnapshot {
        metadata = state
        val before = items.toList()
        val previous = before.associateBy { it.id }
        val logged = withoutInvalidated(snapshot.items)
        val newestLogged = logged.maxOfOrNull { it.id }
        val joined = logged.map { row ->
            val sdk = liveRows[row.id]
            val sameTurn = row.turnId == null || row.turnId == sdk?.turnId
            if (sdk != null && sameTurn) retainTranscriptProgress(previous[row.id], row) else row
        }.toMutableList()
        for (old in before) {
            if (joined.any { it.id == old.id }) continue
            val sdk = liveRows[old.id]
            if (old.id >= 0 && sdk?.status == cc.noharry.agent.ItemStatus.IN_PROGRESS) insertPending(joined, old, before)
            if (old.id < 0 && !duplicateEphemeral(old, joined)) {
                val anchor = ephemeralAfter[old.id]
                val at = if (anchor == null) -1 else joined.indexOfFirst { it.id == anchor }
                if (anchor == null) {
                    val firstLogged = joined.indexOfFirst { it.id >= 0 }.let { if (it < 0) joined.size else it }
                    joined.add(firstLogged, old)
                } else if (at >= 0) {
                    val prior = before.takeWhile { it.id != old.id }.lastOrNull { it.id < 0 && it in joined }
                    val place = prior?.let { row -> joined.indexOfFirst { it.id == row.id } }?.takeIf { it >= at } ?: at
                    joined.add(place + 1, old)
                } else if (newestLogged == null || anchor > newestLogged) {
                    // Its anchor is a live row past the log's end that the log never had (a send the full storage
                    // refused): it stays after the nearest row before it that is kept. An anchor at or before the
                    // logged end left the window, and the row goes with it (N9).
                    val kept = before.takeWhile { it.id != old.id }.lastOrNull { row -> joined.any { it.id == row.id } }
                    if (kept != null) joined.add(joined.indexOfFirst { it.id == kept.id } + 1, old)
                }
            }
        }
        items.clear()
        items += joined
        liveRows.keys.retainAll(items.mapTo(HashSet()) { it.id })
        hasOlder = snapshot.hasOlder
        currentTurnId = items.lastOrNull { it.isTurnStart }?.id ?: currentTurnId
        currentSdkTurnId = state.previous?.turnId ?: currentSdkTurnId
        trimItems()
        return if (logged === snapshot.items) snapshot else snapshot.copy(items = logged)
    }

    private fun insertPending(joined: MutableList<ConversationItem>, row: ConversationItem, before: List<ConversationItem>) {
        val following = before.dropWhile { it.id != row.id }.drop(1).firstOrNull { old -> joined.any { it.id == old.id } }
        val at = following?.let { next -> joined.indexOfFirst { it.id == next.id } } ?: -1
        if (at < 0) joined += row else joined.add(at, row)
    }

    private fun duplicateEphemeral(row: ConversationItem, logged: List<ConversationItem>): Boolean = logged.any {
        row is ConversationItem.MessageItem && it is ConversationItem.MessageItem && row.role == it.role && row.content == it.content ||
            row is ConversationItem.RuntimePhaseItem && it is ConversationItem.RuntimePhaseItem && row.title == it.title && row.body == it.body
    }

    /** Opens or folds [itemId] as the person chose; false when there is no such item. */
    internal fun setFolded(itemId: Long, folded: Boolean): Boolean {
        if (items.none { it.id == itemId }) return false
        foldedItems[itemId] = folded
        return true
    }

    /** The person's open/closed choices for the items still here. */
    internal fun folded(): Map<Long, Boolean> = foldedItems.filterKeys { id -> items.any { it.id == id } }

    internal fun openTurn(text: String) {
        currentTurnId = ephemeralId()
        currentSdkTurnId = null
        sdkItems.clear()
        sdkSnapshots.clear()
        liveRows.clear()
        lastAssistantItemId = null
        lastThinkingItemId = null
        items += ConversationItem.TurnHeader(
            id = currentTurnId,
            label = turnLabel(text),
            preview = text.takeWhole(TURN_PREVIEW_CHARS).replace("\n", " "),
            fullText = text,
        )
        trimItems()
    }

    internal fun appendConfirmationRequired(
        pendingId: String,
        domain: String,
        mode: ConfirmationMode,
    ) {
        val existingId = confirmationItemsByPendingId[pendingId]
        if (existingId != null) {
            updateConfirmation(pendingId, ConfirmationStatus.PENDING)
            return
        }
        val id = ephemeralId()
        confirmationItemsByPendingId[pendingId] = id
        items += ConversationItem.ConfirmationItem(
            id = id,
            pendingId = pendingId,
            domain = domain,
            mode = mode,
            createdAt = nowEpochMillis(),
        )
        trimItems()
    }

    internal fun updateConfirmation(pendingId: String, status: ConfirmationStatus): Boolean {
        val id = confirmationItemsByPendingId[pendingId] ?: return false
        val index = items.indexOfFirst { it.id == id && it is ConversationItem.ConfirmationItem }
        if (index < 0) return false
        val item = items[index] as ConversationItem.ConfirmationItem
        items[index] = item.copy(
            status = status,
            resolvedAt = if (status == ConfirmationStatus.PENDING) null else nowEpochMillis(),
        )
        return true
    }

    internal fun appendThinkingDelta(text: String) {
        appendDelta(text, TranscriptRole.THINKING, { lastThinkingItemId }, { lastThinkingItemId = it })
    }

    internal fun appendAssistantDelta(text: String) {
        appendDelta(text, TranscriptRole.ASSISTANT, { lastAssistantItemId }, { lastAssistantItemId = it })
    }

    internal fun appendFinalResponse(text: String) {
        if (text.isBlank()) return
        val normalized = text.trimForDisplay()
        // Streaming already painted the same assistant body this turn — avoid a second copy. An earlier turn's
        // identical reply ("不客气" twice) is not this one.
        val lastAssistant = lastAssistantItemId?.let { id ->
            items.firstOrNull { it.id == id } as? ConversationItem.MessageItem
        }
        if (lastAssistant != null && lastAssistant.content == normalized) {
            items[items.indexOf(lastAssistant)] = lastAssistant.copy(final = true)
            return
        }
        items += ConversationItem.MessageItem(
            id = ephemeralId(),
            role = TranscriptRole.ASSISTANT,
            content = normalized,
            final = true,
        )
        trimItems()
    }

    internal fun toolIssuesForCurrentTurn(): ToolIssueSummary = currentToolIssues()

    internal fun markPendingToolCallsUnknown() {
        for (index in items.indices) {
            val item = items[index] as? ConversationItem.ToolCallItem ?: continue
            if (inCurrentTurn(item) && item.status == ToolCallStatus.RUNNING) {
                items[index] = item.copy(status = ToolCallStatus.UNKNOWN, finishedAt = nowEpochMillis())
            }
        }
    }

    internal fun appendMessage(role: TranscriptRole, content: String) {
        items += ConversationItem.MessageItem(
            id = ephemeralId(),
            role = role,
            content = content.trimForDisplay(),
        )
        trimItems()
    }

    internal fun appendStatus(message: String) {
        // Status is ambient noise in the stream; it shows folded ([foldedByDefault]) so Debug stays scannable.
        appendMessage(TranscriptRole.STATUS, message)
    }

    internal fun appendError(title: String, message: String) {
        appendMessage(TranscriptRole.ERROR, "$title: $message")
    }

    /** Whether an error row of the storage's failure (its text starting with the code) is shown since the last turn began. */
    internal fun showsStorageFailureInCurrentTurn(): Boolean {
        val turn = items.indexOfLast { it.isTurnStart }
        return items.drop(turn + 1).any { item ->
            item is ConversationItem.MessageItem && item.role == TranscriptRole.ERROR &&
                Regex("""^(?:[^:\n]{1,80}: )?STORAGE_FAILED\b""").containsMatchIn(item.content)
        }
    }

    internal fun appendRuntime(title: String, body: String, markdown: Boolean = false) {
        items += ConversationItem.RuntimePhaseItem(
            id = ephemeralId(),
            title = title,
            body = body.trimForDisplay(),
            markdown = markdown,
        )
        trimItems()
    }

    internal fun appendRuntimeResult(resultStatus: String, response: String) {
        appendRuntime(
            title = "Runtime result $resultStatus",
            body = decorateRuntimeResultBody(response, currentToolIssues()),
            markdown = true,
        )
    }

    internal fun appendDiagnostics(entry: DiagnosticEntry) {
        appendMessage(
            role = TranscriptRole.RUNTIME,
            content = "${entry.title}\n${entry.body}",
        )
    }

    private fun appendDelta(
        text: String,
        role: TranscriptRole,
        getId: () -> Long?,
        setId: (Long?) -> Unit,
    ) {
        if (text.isBlank()) return
        val id = getId()
        val index = items.indexOfLast { it.id == id && it is ConversationItem.MessageItem }
        if (index >= 0) {
            val item = items[index] as ConversationItem.MessageItem
            items[index] = item.copy(content = (item.content + text).trimForDisplay())
            return
        }
        val item = ConversationItem.MessageItem(
            id = ephemeralId(),
            role = role,
            content = text.trimForDisplay(),
        )
        items += item
        setId(item.id)
        trimItems()
    }

    private fun currentToolIssues(): ToolIssueSummary {
        var failed = 0
        var unknown = 0
        items.asSequence()
            .filterIsInstance<ConversationItem.ToolCallItem>()
            .filter(::inCurrentTurn)
            .filterNot { it.toolName.isInternalToolName() }
            .forEach { item ->
                when (item.status) {
                    ToolCallStatus.FAILED -> failed++
                    ToolCallStatus.UNKNOWN,
                    ToolCallStatus.RUNNING -> unknown++
                    ToolCallStatus.DONE -> Unit
                }
            }
        return ToolIssueSummary(failed = failed, unknown = unknown)
    }

    internal fun recordThreadEvent(
        event: cc.noharry.agent.ThreadEvent,
        mode: ConfirmationMode,
        failedTurn: ConversationItem.MessageItem? = null,
    ) {
        when (event) {
            is cc.noharry.agent.ThreadEvent.TurnStarted -> {
                currentSdkTurnId = event.turnId
                lastAssistantItemId = null
                lastThinkingItemId = null
            }
            is cc.noharry.agent.ThreadEvent.ItemStarted -> upsertSdkItem(event.item, mode)
            is cc.noharry.agent.ThreadEvent.ItemUpdated -> upsertSdkItem(event.item, mode)
            is cc.noharry.agent.ThreadEvent.ItemCompleted -> {
                upsertSdkItem(event.item, mode)
                (event.item as? cc.noharry.agent.ThreadItem.UserMessage)?.requestId?.let(steering::remove)
            }
            is cc.noharry.agent.ThreadEvent.OutputInvalidated -> invalidateSdkItems(event.itemIds)
            is cc.noharry.agent.ThreadEvent.ItemDelta -> {
                val item = sdkSnapshots[event.itemId] ?: return
                val updated = when (item) {
                    is cc.noharry.agent.ThreadItem.AgentMessage -> item.copy(text = item.text + event.text)
                    is cc.noharry.agent.ThreadItem.Reasoning -> item.copy(text = item.text + event.text)
                    is cc.noharry.agent.ThreadItem.ToolCall -> item.copy(output = item.output.orEmpty() + event.text)
                    else -> item
                }
                upsertSdkItem(updated, mode)
            }
            is cc.noharry.agent.ThreadEvent.TurnCompleted -> {
                if (event.result.status == cc.noharry.agent.TurnStatus.WAITING_FOR_ANSWER) {
                    showQuestion((event.result.pending as? cc.noharry.agent.Question)?.text ?: event.result.finalResponse)
                }
                closeTurn(event.result.status.resultName(), event.result.finalResponse.trim())
            }
            is cc.noharry.agent.ThreadEvent.TurnFailed -> {
                closeTurn(cc.noharry.agent.TurnStatus.FAILED.resultName(), event.error.message)
                if (failedTurn == null) appendMessage(TranscriptRole.ERROR, turnErrorText(event.error.code, event.error.message))
                else if (items.none { it.id == failedTurn.id }) {
                    items += failedTurn
                    trimItems()
                }
            }
            else -> Unit
        }
    }

    /**
     * A turn that stopped to ask: the model's words already showed the question as it streamed, so that message becomes
     * the turn's reply; only when they did not is the question added.
     */
    private fun showQuestion(text: String) {
        val question = text.trim().takeIf { it.isNotEmpty() } ?: return
        val shown = items.lastOrNull {
            it is ConversationItem.MessageItem && it.role == TranscriptRole.ASSISTANT && inCurrentTurn(it) &&
                it.content.trim() == question
        } as? ConversationItem.MessageItem
        if (shown != null) {
            items[items.indexOf(shown)] = shown.copy(final = true)
        } else {
            items += ConversationItem.MessageItem(ephemeralId(), TranscriptRole.ASSISTANT, question, final = true)
            trimItems()
        }
    }

    /** A turn whose tools failed ends with the result line clients mark the turn failed by (the phone's footnote). */
    private fun closeTurn(status: String, response: String) {
        markPendingToolCallsUnknown()
        if (currentToolIssues().hasIssues) appendRuntimeResult(status, response)
    }

    /** Before steering goes out: [shown] is what its bubble says, null when it is the app's own input (no bubble). */
    internal fun expectSteering(requestId: String, shown: String?) {
        steering[requestId] = SteeringDisplay(shown)
    }

    internal fun forgetSteering(requestId: String) {
        steering.remove(requestId)
    }

    private fun invalidateSdkItems(itemIds: List<String>) {
        for (itemId in itemIds) {
            sdkSnapshots.remove(itemId)
            // A page can have shown the row even if a refresh already dropped the live SDK mapping.
            val rowId = sdkItems.remove(itemId) ?: runCatching { sdkTranscriptId(itemId) }.getOrNull() ?: continue
            if (rowId >= 0 && !tombstones.add(rowId)) continue
            liveRows.remove(rowId)
            items.removeAll { it.id == rowId }
            invalidatedItemIds += rowId
        }
    }

    private fun upsertSdkItem(item: cc.noharry.agent.ThreadItem, mode: ConfirmationMode) {
        sdkSnapshots[item.id] = item
        // A blocking question is the turn's reply; [showQuestion] places it when the turn ends.
        if (item is cc.noharry.agent.Question && !item.async) return
        val display = (item as? cc.noharry.agent.ThreadItem.UserMessage)?.requestId?.let(steering::get)
        // Plan reminders, delegation reports and the like: their runtime line already says what went in.
        if (display != null && display.shown == null) return
        val id = sdkItems.getOrPut(item.id) { runCatching { sdkTranscriptId(item.id) }.getOrElse { ephemeralId() } }
        if (id in tombstones) return
        liveRows[id] = item
        val previous = items.firstOrNull { it.id == id }
        val known = metadata?.let { state -> state.turn(item.turnId)?.let { projectTranscriptItem(item, id, it, state) } }
        val projected = known ?: projectSdkItem(item, id, mode, previous,
            (item as? cc.noharry.agent.ThreadItem.UserMessage)?.shown ?: display?.shown) ?: return
        if (item is cc.noharry.agent.ThreadItem.UserMessage && !item.steer) currentTurnId = id
        val index = items.indexOfFirst { it.id == id }
        val latest = if (previous?.turnId == null || previous.turnId == item.turnId) retainTranscriptProgress(previous, projected) else projected
        if (index < 0) items += latest else items[index] = latest
        if (item is cc.noharry.agent.Approval) confirmationItemsByPendingId[item.id] = id
        trimItems()
    }

    private fun trimItems() {
        while (items.size > MAX_TRANSCRIPT_ITEMS) {
            val removed = items.removeAt(0)
            liveRows.remove(removed.id)
            if (removed.id >= 0) hasOlder = true
        }
    }

    private fun inCurrentTurn(item: ConversationItem): Boolean = if (currentSdkTurnId != null && item.turnId != null) {
        item.turnId == currentSdkTurnId
    } else items.indexOf(item) > items.indexOfFirst { it.id == currentTurnId }

    private fun ephemeralId(): Long = transientIds.getAndDecrement().also { id ->
        ephemeralAfter[id] = items.lastOrNull { it.id >= 0 }?.id
    }

    private fun nowEpochMillis(): Long = System.currentTimeMillis()
}

private const val MAX_TRANSCRIPT_ITEMS = 300
private val transientIds = java.util.concurrent.atomic.AtomicLong(-1L)

private fun <T> swapList(a: MutableList<T>, b: MutableList<T>) {
    val held = a.toList()
    a.clear()
    a += b
    b.clear()
    b += held
}

private fun <K, V> swapMap(a: MutableMap<K, V>, b: MutableMap<K, V>) {
    val held = a.toMap()
    a.clear()
    a += b
    b.clear()
    b += held
}

private fun <T> swapSet(a: MutableSet<T>, b: MutableSet<T>) {
    val held = a.toList()
    a.clear()
    a += b
    b.clear()
    b += held
}

private data class SteeringDisplay(val shown: String?)

/**
 * Steering this app sent, by request id: the words a bubble shows, or null for input that is not the person's. Shared
 * by every session's transcript, since the item can arrive after the person switched to another session.
 */
private val steering = java.util.concurrent.ConcurrentHashMap<String, SteeringDisplay>()

/** The run status names the result line has always carried. */
private fun cc.noharry.agent.TurnStatus.resultName(): String = when (this) {
    cc.noharry.agent.TurnStatus.COMPLETED -> "COMPLETED"
    cc.noharry.agent.TurnStatus.WAITING_FOR_ANSWER -> "WAITING_USER_INPUT"
    cc.noharry.agent.TurnStatus.INTERRUPTED -> "CANCELLED"
    cc.noharry.agent.TurnStatus.FAILED -> "FAILED"
}
