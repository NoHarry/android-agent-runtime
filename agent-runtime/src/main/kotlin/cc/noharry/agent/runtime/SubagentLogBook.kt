@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.*
import cc.noharry.agent.runtime.log.*
import cc.noharry.agent.runtime.log.projections.*
import cc.noharry.agent.runtime.log.records.*
import cc.noharry.agent.runtime.thread.RecordedSpans
import cc.noharry.agent.runtime.thread.ThreadReads
import cc.noharry.agent.runtime.thread.toUsage
import java.security.MessageDigest
import java.util.UUID
import kotlin.concurrent.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Persistence outcome of settling a child's terminal state (C3 / M2). */
internal enum class SettlePersistence {
    /** Parent `subagent.settled` committed (or the parent was deleted). */
    PERSISTED,
    /** Child log durably holds the terminal outcome; only the parent `subagent.settled` write failed. */
    CHILD_DURABLE_PARENT_FAILED,
    /** Neither child log nor parent log persisted the terminal outcome; caller must retain and surface error. */
    UNPERSISTED,
}

/** The durable catalogue behind Subagents; a lease keeps it writable after the parent facade closes. */
internal class SubagentLogBook(val runtime: RuntimeLogs) : AutoCloseable {
    val logs: ThreadLogs get() = runtime.logs
    private val credentialView = RecordRedactor(logs.secrets)
    private val markerLock = Any()
    /** Test-only seam invoked between id reservation and createChild to exercise collision retry (S6). */
    @Volatile internal var beforeSpawnCreate: ((String) -> Unit)? = null

    /** Host snapshots use the same credential boundary as thread items. */
    fun publicStatus(status: SubagentStatus): SubagentStatus = status.copy(
        label = credentialView.redactViewText(status.label), latest = credentialView.redactViewText(status.latest),
        result = credentialView.redactViewText(status.result), error = credentialView.redactViewText(status.error),
        task = credentialView.redactViewText(status.task),
    )

    /** Cached text in reports uses the same known credentials as the durable settlement record. */
    fun maskModelCredentials(status: SubagentStatus): SubagentStatus {
        val data = JsonObject(mapOf(
            "label" to JsonPrimitive(status.label), "latest" to JsonPrimitive(status.latest),
            "result" to JsonPrimitive(status.result), "error" to JsonPrimitive(status.error), "task" to JsonPrimitive(status.task),
        ))
        val masked = credentialView.redact(RecordType.SUBAGENT_SETTLED.wireName, data, data.toString())
        if (masked === data) return status
        return status.copy(
            label = masked.getValue("label").jsonPrimitive.content, latest = masked.getValue("latest").jsonPrimitive.content,
            result = masked.getValue("result").jsonPrimitive.content, error = masked.getValue("error").jsonPrimitive.content,
            task = masked.getValue("task").jsonPrimitive.content,
        )
    }

    fun parent(id: String, policy: ApprovalPolicy = ApprovalPolicy.ASK): ThreadLog = logs.open(id) ?: logs.create(
        id, ThreadCreatedRecord(id, logs.clock(), ThreadOrigin.USER, ThreadOptionsJson(approvalPolicy = policy)).json(),
    )

    /**
     * Allocates the next unused monotonic child id and commits child record 0 + parent's `subagent.spawned` in one
     * transaction. Serialized per-parent via [ThreadLogs.subagentSpawnLock] (S7) and retried on external thread-id
     * collisions so concurrent [Subagents] instances on the same root never collide (S6).
     */
    fun spawnNext(parentId: String, call: SubagentCall, makeSpec: (id: String) -> SubagentSpec): SubagentSpec =
        synchronized(logs.subagentSpawnLock(parentId)) {
            var next = lastChildNumber(parentId)
            repeat(MAX_SPAWN_RETRIES) {
                do { next += 1 } while (reservesThreadId("$parentId-sub-$next"))
                val spec = makeSpec("sub-$next")
                beforeSpawnCreate?.invoke(spec.sessionId)
                try {
                    spawn(spec, call)
                    return@synchronized spec
                } catch (_: ThreadExistsException) {
                    next = maxOf(next, lastChildNumber(parentId))
                }
            }
            throw IllegalStateException("Could not allocate a unique subagent id for $parentId.")
        }

    /** Child record 0 and the parent's catalogue row are one transaction, with the exact seq chosen under the lock. */
    fun spawn(spec: SubagentSpec, call: SubagentCall): Unit = pinned(spec.parentSessionId, spec.sessionId) {
        val parent = parent(spec.parentSessionId, spec.approvalPolicy)
        val started = SubagentSpawnedRecord(spec.sessionId, spec.agentType, spec.label, spec.task, call.callId.ifEmpty { spec.id })
        val span = parent.openSpan
        logs.createChild(spec.sessionId, { seq ->
            ThreadCreatedRecord(
                spec.sessionId, logs.clock(), ThreadOrigin.SUBAGENT,
                ThreadOptionsJson(model = spec.modelRef, approvalPolicy = spec.approvalPolicy),
                ParentRef(spec.parentSessionId, seq, started.callId, spec.depth),
            ).json()
        }, parent, RecordType.SUBAGENT_SPAWNED, started.json(), span)
        runtime.index.refresh(parent)
        preallocateUnpersistedErrorSlot()
    }

    fun entries(parentId: String): List<LoggedSubagent> = logs.open(parentId)?.read(SubagentsProjection) { it.children.values.toList() }.orEmpty()

    fun startedReports(parentId: String): List<StartedSubagentReport> =
        logs.open(parentId)?.read(SubagentsProjection) { it.reports.values.toList() }.orEmpty()

    fun lastChildNumber(parentId: String): Long {
        val parent = logs.open(parentId) ?: return 0
        return parent.read(SubagentsProjection) { state ->
            state.children.keys.maxOfOrNull { it.removePrefix("$parentId-sub-").toLongOrNull() ?: 0 } ?: 0
        }
    }

    fun reservesThreadId(id: String): Boolean = logs.open(id) != null

    fun snapshot(parentId: String? = null): List<SubagentSnapshot> =
        (parentId?.let(::listOf) ?: logs.threads()).flatMap { parent -> committedEntries(parent).map { snapshot(parent, it) } }

    /**
     * [parentId]'s children as its log has committed them: a delivery whose acknowledging record is folded but not
     * committed yet (a `tool.result` still being written) does not count, so no status reflects it before it is (F2).
     */
    private fun committedEntries(parentId: String): List<LoggedSubagent> {
        val parent = logs.open(parentId) ?: return emptyList()
        return parent.read(SubagentsProjection) { state ->
            val committed = parent.committedSeq
            state.children.values.map { if (it.deliveredUncommitted(committed)) it.copy(delivered = false, deliveredAt = null) else it }
        }
    }

    private fun LoggedSubagent.deliveredUncommitted(committed: Long): Boolean = delivered && (deliveredSeq ?: -1L) > committed

    /** Restore reads the list index first, loading only parents that still have an undelivered child. */
    fun pendingSnapshot(): List<SubagentSnapshot> = runtime.index.list().filter { it.pendingChildReports > 0 }.flatMap { parent ->
        entries(parent.id).filter { !it.delivered }.map { snapshot(parent.id, it) }
    }

    private fun snapshot(parent: String, entry: LoggedSubagent): SubagentSnapshot {
        val child = logs.open(entry.spawned.child)
        val tally = child?.read(UsageProjection) { it.total } ?: UsageTally(usage = entry.settled?.usage ?: LoggedUsage())
        val items = child?.let { ThreadReads(DefaultTraceRedactor).modelItems(it) }.orEmpty()
        val tools = items.filterIsInstance<ThreadItem.ToolCall>().filter { it.tool !in TERMINAL_TOOLS }
        val updated = child?.read(ThreadProjection) { it.updatedAt } ?: entry.startedAt
        val settled = entry.settled
        val state = settled?.state?.publicState() ?: SubagentState.RUNNING
        val usage = tally.usage
        val status = SubagentStatus(
            id = entry.spawned.child.removePrefix("$parent-"), label = entry.spawned.label, state = state,
            startedAtEpochMillis = entry.startedAt, lastActivityEpochMillis = updated,
            finishedAtEpochMillis = entry.finishedAt ?: 0, toolCalls = tools.size,
            latest = tools.lastOrNull()?.let { "${it.tool} ${it.arguments}".takeWhole(MAX_LATEST) }.orEmpty(),
            result = settled?.result.orEmpty(), error = settled?.error.orEmpty(), parentSessionId = parent,
            sessionId = entry.spawned.child, task = entry.spawned.task, modelCalls = tally.requests.capped(),
            inputTokens = usage.input, cachedTokens = usage.cacheRead, outputTokens = usage.output + usage.reasoning,
            agentType = entry.spawned.agent.orEmpty(),
        )
        return SubagentSnapshot(status, entry.delivered, usage.toUsage(), tally.requests.capped(), entry.deliveredAt)
    }

    /**
     * Records a child's terminal outcome. Distinguishes full persistence ([SettlePersistence.PERSISTED]), durable child
     * outcome with unwritable parent ([SettlePersistence.CHILD_DURABLE_PARENT_FAILED]), and total write failure
     * ([SettlePersistence.UNPERSISTED]). Only the settlement: whether a model received the result is recorded by the
     * one that hands it over ([delivered]); with [discard] (the host closed the conversation, F1) its DISCARD commits
     * in the same transaction, so no restart reports it. Flushes always run outside `parent.lock` / `child.lock` so
     * concurrent readers never block on SQLITE_BUSY (T2 / R3).
     */
    fun settle(
        spec: SubagentSpec,
        state: SubagentState,
        result: String,
        error: String,
        fallback: Usage,
        requests: Int,
        discard: Boolean = false,
    ): SettlePersistence = pinned(spec.parentSessionId, spec.sessionId) {
        val (childDurable, childLastSeq, usage) = persistChildLog(spec, state, result, error, fallback, requests)
        val fallbackOutcome = if (childDurable) SettlePersistence.CHILD_DURABLE_PARENT_FAILED else SettlePersistence.UNPERSISTED
        val parent = try { logs.open(spec.parentSessionId) } catch (_: LogFailedException) { return@pinned fallbackOutcome }
            ?: return@pinned SettlePersistence.PERSISTED
        try {
            val flushSeq = parent.lock.withLock {
                if (parent.read(SubagentsProjection) { it.children[spec.sessionId]?.settled } != null) {
                    return@withLock if (parent.durableSeq < parent.lastSeq) parent.lastSeq else -1L
                }
                val payload = SubagentSettledRecord(
                    spec.sessionId, state.loggedState(), result.takeIf { it.isNotEmpty() },
                    error.takeIf { it.isNotEmpty() }, childLastSeq, usage,
                )
                if (!discard) return@withLock parent.append(payload, parent.openSpan).seq
                val discarded = SubagentDeliveredRecord(listOf(spec.sessionId), DeliveredVia.DISCARD, null, null)
                parent.appendGroup(listOf(
                    GroupEntry(RecordType.SUBAGENT_SETTLED, payload.json(), parent.openSpan),
                    GroupEntry(RecordType.SUBAGENT_DELIVERED, discarded.json(), parent.openSpan),
                )).last().seq
            }
            if (flushSeq >= 0L) {
                parent.flushBlocking(flushSeq)
                runtime.index.refresh(parent)
            }
            SettlePersistence.PERSISTED
        } catch (_: LogFailedException) {
            fallbackOutcome
        }
    }

    private fun persistChildLog(
        spec: SubagentSpec,
        state: SubagentState,
        result: String,
        error: String,
        fallback: Usage,
        requests: Int,
    ): Triple<Boolean, Long?, LoggedUsage> {
        val child = try { logs.open(spec.sessionId) } catch (_: LogFailedException) { null }
        var childDurable = false
        val childLastSeq = try {
            if (child != null) {
                finishCustom(child, state, result, error)
                if (child.read(ThreadProjection) { it.lastTurn } == null && child.openSpan == null) {
                    recordCustom(child, spec, state, result, error, fallback, requests)
                }
                child.flushBlocking()
                childDurable = child.read(ThreadProjection) { it.lastTurn != null } && child.durableSeq >= child.lastSeq
                child.lastSeq
            } else null
        } catch (_: LogFailedException) {
            childDurable = false
            child?.lastSeq
        }
        val usage = try {
            child?.read(UsageProjection) { it.total.usage } ?: Facts.logged(fallback)
        } catch (_: LogFailedException) {
            Facts.logged(fallback)
        }
        return Triple(childDurable, childLastSeq, usage)
    }

    /** Custom launchers emit the same progress contract; keep it in their child log when no SDK loop does so. */
    fun progress(spec: SubagentSpec, event: ThreadEvent): Unit = pinned(spec.parentSessionId, spec.sessionId) {
        val tool = (event as? ThreadEvent.ItemStarted)?.item as? ThreadItem.ToolCall
        val usage = (event as? ThreadEvent.UsageUpdated)?.usage
        if (tool?.tool in TERMINAL_TOOLS || (tool == null && usage == null)) return
        try {
            val child = logs.open(spec.sessionId) ?: return
            val flushSeq = child.lock.withLock {
                var span = child.openSpan
                if (span == null && child.read(ThreadProjection) { it.lastTurn } == null) {
                    span = SpanRef(UUID.randomUUID().toString(), "${spec.sessionId}-recorded")
                    child.append(RunStartedRecord(RunKind.RECORDED, 1, tag = CUSTOM_TAG, approvalPolicy = spec.approvalPolicy), span)
                    child.append(UserMessageRecord(text = spec.task), span)
                }
                if (span == null || child.read(ThreadProjection) { it.openTag } != CUSTOM_TAG) return@withLock -1L
                val record = if (tool != null) child.append(ToolStartedRecord(tool.id, tool.tool, tool.arguments,
                    cc.noharry.agent.kernel.core.tools.DynamicToolSource.valueOf(tool.source.name), readOnly = true), span)
                else {
                    val before = child.read(UsageProjection) { it.total.usage.toUsage() }
                    val delta = delta(checkNotNull(usage), before)
                    child.append(Facts.usage(SideUsage("subagent.custom", spec.modelRef?.modelId ?: "unknown", delta), null, logs.clock()), span)
                }
                record.seq
            }
            if (flushSeq >= 0L) child.flushBlocking(flushSeq)
        } catch (_: LogFailedException) { /* Progress is best-effort when storage becomes unwritable (M2). */ }
    }

    /** A custom terminal result may carry the only usage report, or the remainder after cumulative updates. */
    fun finalUsage(spec: SubagentSpec, usage: Usage?): Unit = pinned(spec.parentSessionId, spec.sessionId) {
        if (usage == null) return
        try {
            val child = logs.open(spec.sessionId) ?: return
            var delegateToProgress = false
            val flushSeq = child.lock.withLock {
                if (child.openSpan == null && child.read(ThreadProjection) { it.lastTurn } == null) {
                    delegateToProgress = true
                    return@withLock -1L
                }
                val span = child.openSpan ?: return@withLock -1L
                if (child.read(ThreadProjection) { it.openTag } != CUSTOM_TAG) return@withLock -1L
                val total = child.read(UsageProjection) { it.total }
                val extra = delta(usage, total.usage.toUsage())
                if (extra == Usage() && total.requests > 0) return@withLock -1L
                val side = SideUsage("subagent.custom", spec.modelRef?.modelId ?: "unknown", extra, if (total.requests == 0L) 1 else 0)
                child.append(Facts.usage(side, null, logs.clock()), span).seq
            }
            if (delegateToProgress) progress(spec, ThreadEvent.UsageUpdated("${spec.sessionId}-recorded", usage))
            else if (flushSeq >= 0L) child.flushBlocking(flushSeq)
        } catch (_: LogFailedException) { /* Best-effort when storage becomes unwritable (M2). */ }
    }

    private fun delta(total: Usage, before: Usage) = Usage(
        (total.inputTokens - before.inputTokens).coerceAtLeast(0), (total.outputTokens - before.outputTokens).coerceAtLeast(0),
        (total.reasoningTokens - before.reasoningTokens).coerceAtLeast(0), (total.cacheReadTokens - before.cacheReadTokens).coerceAtLeast(0),
        (total.cacheWriteTokens - before.cacheWriteTokens).coerceAtLeast(0),
    )

    private fun finishCustom(child: ThreadLog, state: SubagentState, result: String, error: String) {
        val flushSeq = child.lock.withLock {
            val span = child.openSpan ?: return
            if (child.read(ThreadProjection) { it.openTag } != CUSTOM_TAG) return
            val status = when (state) { SubagentState.COMPLETED -> TurnStatus.COMPLETED; SubagentState.CANCELLED -> TurnStatus.INTERRUPTED; else -> TurnStatus.FAILED }
            val failure = if (status == TurnStatus.COMPLETED) null else TurnError("SUBAGENT_${state.name}", error.ifEmpty { state.name })
            val usage = child.read(UsageProjection) { it.total.usage }
            child.append(RunFinishedRecord(status, result, failure, rounds = 0, toolCalls = 0, usage = usage), span).seq
        }
        child.flushBlocking(flushSeq)
    }

    private fun recordCustom(log: ThreadLog, spec: SubagentSpec, state: SubagentState, result: String, error: String, usage: Usage, requests: Int) {
        val status = when (state) { SubagentState.COMPLETED -> TurnStatus.COMPLETED; SubagentState.CANCELLED -> TurnStatus.INTERRUPTED; else -> TurnStatus.FAILED }
        val failure = error.takeIf { status != TurnStatus.COMPLETED }?.let { TurnError("SUBAGENT_${state.name}", it) }
            ?: if (status == TurnStatus.FAILED) TurnError("SUBAGENT_FAILED", "The child failed.") else null
        val side = if (requests == 0 && usage == Usage()) emptyList() else listOf(SideUsage("subagent.custom", spec.modelRef?.modelId ?: "unknown", usage, requests))
        val turn = RecordedTurn(spec.task, result, "subagent", status = status, error = failure, turnId = "${spec.sessionId}-recorded", usage = side)
        val seq = RecordedSpans.write(log, turn, checkNotNull(turn.turnId), log.read(ThreadProjection) { it.threadOptions() }, 1, Int.MAX_VALUE)
        log.flushBlocking(seq)
        runtime.index.refresh(log)
    }

    fun hasFailedHandle(parentId: String): Boolean = logs.hasFailedHandle(parentId)

    /**
     * Which of [parentId]'s children a model has received, as its log has them; null while a write of the log failed
     * and its repair has not committed, since a claim of the failed run is dropped only then (U2). Loads the log. A
     * receipt folded and not committed yet counts: this decides handovers, and a result whose `tool.result` is in the
     * writer's queue is not handed over again (G1); only what [snapshot] shows waits for the commit (F2).
     */
    fun deliveredOnceWritten(parentId: String): Map<String, Boolean>? = pinned(parentId) {
        val parent = logs.open(parentId) ?: return emptyMap()
        val state = parent.state
        if (state is LogState.Failed || (state as? LogState.ReadOnly)?.reason == ReadOnlyReason.STORAGE_FAILED) return null
        parent.read(SubagentsProjection) { s -> s.children.mapValues { (_, child) -> child.delivered } }
    }

    /**
     * Pre-allocates one 4 KiB block for [UNPERSISTED_ERRORS_FILE] while the root is writable with space (during spawn),
     * so an immediate in-place overwrite + `fd.sync()` succeeds even at `free == 0` (full disk) or after the storage
     * directory becomes read-only (T2 / R3). Stores ONLY child session ids and the storage error reason (zero text).
     */
    internal fun preallocateUnpersistedErrorSlot() {
        val root = logs.root ?: return
        synchronized(markerLock) {
            runCatching {
                val file = java.io.File(root, UNPERSISTED_ERRORS_FILE)
                if (file.isFile && file.length() >= MARKER_RESERVED_BYTES) return
                java.io.RandomAccessFile(file, "rw").use { raf ->
                    val existingLen = raf.length()
                    if (existingLen < MARKER_RESERVED_BYTES) {
                        raf.seek(existingLen)
                        raf.write(ByteArray((MARKER_RESERVED_BYTES - existingLen).toInt()) { '\n'.code.toByte() })
                        raf.fd.sync()
                    }
                }
            }
        }
    }

    /** Immediately records unpersisted child ids in-place and fsyncs the pre-allocated operational error marker. */
    fun recordUnpersistedErrors(errors: Map<String, String>) {
        val root = logs.root ?: return
        if (errors.isEmpty()) return
        synchronized(markerLock) {
            runCatching {
                val merged = LinkedHashMap<String, String>().apply {
                    putAll(readUnpersistedErrorsLocked(root))
                    putAll(errors)
                }
                writeUnpersistedErrorsInPlaceLocked(root, merged, deleteWhenEmpty = false)
            }
        }
    }

    /** Clears [childSessionId] from the operational error marker once persisted (or child log becomes durable). */
    fun clearUnpersistedError(childSessionId: String) {
        val root = logs.root ?: return
        synchronized(markerLock) {
            runCatching {
                val existing = readUnpersistedErrorsLocked(root)
                if (childSessionId !in existing) return
                val updated = LinkedHashMap(existing).apply { remove(childSessionId) }
                writeUnpersistedErrorsInPlaceLocked(root, updated, deleteWhenEmpty = false)
            }
        }
    }

    /** Removes the pre-allocated error marker file on clean shutdown when no unpersisted entries remain. */
    fun deleteEmptyUnpersistedMarkerIfClean() {
        val root = logs.root ?: return
        synchronized(markerLock) {
            runCatching {
                if (readUnpersistedErrorsLocked(root).isEmpty()) {
                    java.io.File(root, UNPERSISTED_ERRORS_FILE).delete()
                }
            }
        }
    }

    private fun readUnpersistedErrors(): Map<String, String> {
        val root = logs.root ?: return emptyMap()
        return synchronized(markerLock) { readUnpersistedErrorsLocked(root) }
    }

    private fun readUnpersistedErrorsLocked(root: java.io.File): Map<String, String> {
        val file = java.io.File(root, UNPERSISTED_ERRORS_FILE)
        if (!file.isFile) return emptyMap()
        return runCatching {
            val map = LinkedHashMap<String, String>()
            file.readLines(Charsets.UTF_8).forEach { raw ->
                val line = raw.trimEnd('\u0000')
                val tab = line.indexOf('\t')
                if (tab > 0) map[line.substring(0, tab)] = line.substring(tab + 1)
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun writeUnpersistedErrorsInPlaceLocked(root: java.io.File, entries: Map<String, String>, deleteWhenEmpty: Boolean) {
        val file = java.io.File(root, UNPERSISTED_ERRORS_FILE)
        if (entries.isEmpty() && deleteWhenEmpty) {
            if (file.delete() || !file.exists()) return
        }
        val payload = if (entries.isEmpty()) ByteArray(0) else (
            entries.entries.joinToString("\n") { (id, err) ->
                "$id\t${err.replace('\t', ' ').replace('\n', ' ')}"
            } + "\n"
            ).toByteArray(Charsets.UTF_8)
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val targetLen = maxOf(raf.length(), MARKER_RESERVED_BYTES.toLong(), payload.size.toLong())
            raf.seek(0L)
            if (payload.isNotEmpty()) raf.write(payload)
            val padLen = (targetLen - payload.size).toInt()
            if (padLen > 0) raf.write(ByteArray(padLen) { '\n'.code.toByte() })
            raf.fd.sync()
        }
    }

    /** Settles only catalogue entries without a live job, using the child's repaired log or operational storage error marker. */
    fun recover(live: Set<String>) {
        if (logs.mode != cc.noharry.agent.runtime.log.store.StorageMode.WRITER) return
        val unpersistedErrors = readUnpersistedErrors().toMutableMap()
        var errorsDirty = false
        pendingSnapshot().filter { it.status.sessionId !in live && it.status.state == SubagentState.RUNNING }.forEach { item ->
            try {
                val child = logs.open(item.status.sessionId)
                val closeError = unpersistedErrors[item.status.sessionId]
                val outcome = child?.let { recoveredOutcome(it, closeError) }
                    ?: if (closeError != null) Triple(SettledState.FAILED, null, closeError)
                    else Triple(SettledState.INTERRUPTED, null, "CHILD_LOG_MISSING")
                val parent = logs.open(item.status.parentSessionId) ?: return@forEach
                val flushSeq = parent.lock.withLock {
                    if (parent.read(SubagentsProjection) { it.children[item.status.sessionId]?.settled } != null) return@withLock -1L
                    val usage = child?.read(UsageProjection) { it.total.usage } ?: LoggedUsage()
                    parent.append(SubagentSettledRecord(item.status.sessionId,
                        outcome.first, outcome.second, outcome.third, child?.lastSeq, usage), parent.openSpan).seq
                }
                if (flushSeq >= 0L) {
                    parent.flushBlocking(flushSeq)
                    runtime.index.refresh(parent)
                }
                if (unpersistedErrors.remove(item.status.sessionId) != null) errorsDirty = true
            } catch (_: LogFailedException) { /* Keep remaining parents recovering if one parent log is unwritable. */ }
        }
        // Drop markers for any children that were already settled or deleted before this recovery pass.
        if (unpersistedErrors.isNotEmpty()) {
            val stillRunning = pendingSnapshot()
                .filter { it.status.state == SubagentState.RUNNING }
                .mapTo(HashSet()) { it.status.sessionId }
            if (unpersistedErrors.keys.retainAll(stillRunning)) errorsDirty = true
        }
        if (errorsDirty || unpersistedErrors.isEmpty()) {
            logs.root?.let { root ->
                synchronized(markerLock) { runCatching { writeUnpersistedErrorsInPlaceLocked(root, unpersistedErrors, deleteWhenEmpty = true) } }
            }
        }
    }

    private fun recoveredOutcome(child: ThreadLog, closeStorageError: String?): Triple<SettledState, String?, String?> {
        val last = child.read(ThreadProjection) { it.lastTurn }
        val result = last?.let { ThreadReads(DefaultTraceRedactor).modelOutcome(child, it.turnId) }
            ?: return if (closeStorageError != null) Triple(SettledState.FAILED, null, closeStorageError)
            else Triple(SettledState.INTERRUPTED, null, "PROCESS_ENDED")
        val error = result.error?.let { "${it.code}: ${it.message}" }
        return when (result.status) {
            TurnStatus.COMPLETED -> Triple(SettledState.COMPLETED, result.finalResponse, null)
            TurnStatus.INTERRUPTED -> Triple(SettledState.CANCELLED, null, error ?: "Cancelled.")
            else -> Triple(SettledState.FAILED, null, error ?: result.finalResponse.ifBlank { result.status.name })
        }
    }

    /**
     * A report is consumed only once its target model turn has committed a model request (`model.request`) or
     * completed; a pre-model interrupted attempt or a non-model recorded turn does not consume it (C1 / D14).
     */
    fun reportDelivered(report: SubagentReport, turnId: String) = pinned(report.parentSessionId) {
        val parent = checkNotNull(logs.open(report.parentSessionId)) { "The report's parent has been deleted." }
        val input = reportInput(parent, turnId)
            ?: throw IllegalStateException("REPORT_NOT_STARTED: the report turn has no model input.")
        parent.flushBlocking(input)
        check(parent.durableSeq >= input) { "REPORT_NOT_DURABLE: the report turn has not committed." }
        val members = parent.read(SubagentsProjection) { it.reports.values.firstOrNull { batch -> turnId(batch.key) == turnId }?.children }
            ?: report.statuses.filter { it.state.finished }.map { it.sessionId }
        delivered(report.parentSessionId, members, DeliveredVia.REPORT, turn = turnId)
    }

    private fun reportInput(parent: ThreadLog, turn: String): Long? {
        val spans = parent.read(ItemsProjection) { it.turn(turn)?.spans.orEmpty() }
        spans.forEachIndexed { index, span ->
            val start = parent.records(span.from, span.from).use { it.next() }
            val model = start?.recordType == RecordType.RUN_STARTED &&
                RunStartedRecord.decode(start, parent.blobSource).kind == RunKind.MODEL
            if (index == 0 && !model) {
                throw IllegalStateException("REPORT_NOT_STARTED: recorded non-model turn cannot acknowledge subagent report.")
            }
            if (model) {
                parent.records(span.from + 1, span.to.takeIf { it >= 0 } ?: parent.lastSeq).use { cursor ->
                    val reached = generateSequence { cursor.next() }.firstOrNull { rec ->
                        rec.span == span.span && (
                            rec.recordType == RecordType.MODEL_REQUEST ||
                                (rec.recordType == RecordType.RUN_FINISHED && !RunFinishedRecord.decode(rec, parent.blobSource).recovered)
                            )
                    }
                    if (reached != null) return reached.seq
                }
            }
        }
        return null
    }

    /**
     * Records that [children]'s results reached a model ([via]); a `WAIT_AGENT` claim goes in the [span] of the call
     * that hands them over, so it fails with `STORAGE_FAILED` once a repair ended that span (U2).
     */
    fun delivered(
        parentId: String,
        children: List<String>,
        via: DeliveredVia,
        callId: String? = null,
        turn: String? = null,
        span: SpanRef? = null,
    ): Unit = pinned(parentId) {
        if (children.isEmpty()) return
        val parent = logs.open(parentId) ?: return
        val flushSeq = parent.lock.withLock {
            val pending = parent.read(SubagentsProjection) { state -> children.filter { state.children[it]?.let { row -> row.settled != null && !row.delivered } == true } }
            if (pending.isEmpty()) {
                return@withLock if (parent.durableSeq < parent.lastSeq) parent.lastSeq else -1L
            }
            parent.append(SubagentDeliveredRecord(pending, via, callId, turn), span ?: parent.openSpan).seq
        }
        if (flushSeq < 0L) return
        parent.flushBlocking(flushSeq)
        parent.lock.withLock {
            parent.read(SubagentsProjection) { state ->
                parent.reportStarts.entries.removeIf { (_, batch) -> batch.children.none { state.children[it]?.delivered == false } }
            }
        }
        runtime.index.refresh(parent)
    }

    fun reportKey(report: SubagentReport): String {
        return report.startedKey ?: reportKey(report, entries(report.parentSessionId).associateBy { it.spawned.child })
    }

    /** Registers the exact batch the host may deliver. Only a matching model start persists it. */
    fun reportTurnId(report: SubagentReport): String {
        report.startedKey?.let { return turnId(it) }
        val parent = logs.open(report.parentSessionId) ?: return turnId(reportKey(report))
        return parent.read(SubagentsProjection) { state ->
            val key = reportKey(report, state.children)
            val id = turnId(key)
            val children = report.statuses.filter { status ->
                status.state.finished && state.children[status.sessionId]?.let { it.settled != null && !it.delivered } == true
            }.map { it.sessionId }.distinct()
            parent.reportStarts.entries.removeIf { (_, batch) -> batch.children.none { state.children[it]?.delivered == false } }
            if (children.isNotEmpty()) parent.reportStarts[id] = StartedSubagentReport(key, children)
            id
        }
    }

    private fun reportKey(report: SubagentReport, rows: Map<String, LoggedSubagent>): String {
        val parts = report.statuses.sortedBy { it.sessionId }.map { status ->
            val settled = rows[status.sessionId]?.settledSeq.takeIf { status.state.finished }
            listOf(status.sessionId, settled?.toString() ?: "stall:${status.lastActivityEpochMillis}")
        }
        val body = listOf(report.parentSessionId) + parts.flatten()
        return "subagent:" + digest(body.joinToString(":") { it.length.toString() + ":" + it })
    }

    fun policy(child: String): ApprovalPolicy? = logs.open(child)?.read(ThreadProjection) { state ->
        state.options.approvalPolicy.takeIf { state.origin == ThreadOrigin.SUBAGENT }
    }

    fun isChild(child: String): Boolean = logs.open(child)?.read(ThreadProjection) { it.origin == ThreadOrigin.SUBAGENT } == true

    fun depth(thread: String): Int = logs.open(thread)?.read(ThreadProjection) { it.parent?.depth ?: 0 } ?: 0

    override fun close() = runtime.close()

    private inline fun <T> pinned(parent: String, child: String? = null, block: () -> T): T {
        runtime.pin(parent)
        runtime.pin(child)
        try { return block() } finally { runtime.unpin(child); runtime.unpin(parent) }
    }

    private fun SettledState.publicState(): SubagentState = when (this) {
        SettledState.INTERRUPTED -> SubagentState.CANCELLED
        else -> SubagentState.valueOf(name)
    }

    private fun SubagentState.loggedState(): SettledState = SettledState.valueOf(name)

    private fun Long.capped(): Int = coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    private fun RecordPayload.json(): JsonObject = RecordCodecs.encode(this)

    companion object {
        private val TERMINAL_TOOLS = cc.noharry.agent.kernel.core.tools.TERMINAL_TOOLS.map { it.name }.toSet()
        private const val MAX_LATEST = 160
        private const val MAX_SPAWN_RETRIES = 64
        private const val CUSTOM_TAG = "subagent-custom"
        private const val MARKER_RESERVED_BYTES = 4096
        internal const val UNPERSISTED_ERRORS_FILE = "unpersisted-subagents.err"
        fun turnId(key: String): String = "dlv-" + digest(key).take(16)
        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
