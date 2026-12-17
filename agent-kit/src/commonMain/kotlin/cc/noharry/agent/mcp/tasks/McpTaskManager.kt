package cc.noharry.agent.mcp.tasks

import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.McpToolCallOutput
import cc.noharry.agent.mcp.intField
import cc.noharry.agent.mcp.parseMcpToolCallOutput
import cc.noharry.agent.mcp.stringField
import cc.noharry.agent.kit.internal.KitClock
import cc.noharry.agent.kit.internal.KitReentrantLock
import cc.noharry.agent.kit.internal.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Polling and timeout policy used by [McpTaskManager.awaitCompletion]. */
data class McpTaskPollPolicy(
    val defaultPollMillis: Long = DEFAULT_POLL_MILLIS,
    val minPollMillis: Long = DEFAULT_MIN_POLL_MILLIS,
    val maxPollMillis: Long = DEFAULT_MAX_POLL_MILLIS,
    val maxWaitMillis: Long = DEFAULT_MAX_WAIT_MILLIS,
    val maxConsecutiveTransportErrors: Int = DEFAULT_MAX_CONSECUTIVE_ERRORS,
) {
    init {
        require(minPollMillis >= 0L) { "minPollMillis must be non-negative." }
        require(maxPollMillis >= minPollMillis) { "maxPollMillis must be >= minPollMillis." }
        require(defaultPollMillis >= 0L) { "defaultPollMillis must be non-negative." }
        require(maxWaitMillis > 0L) { "maxWaitMillis must be positive." }
        require(maxConsecutiveTransportErrors >= 0) { "maxConsecutiveTransportErrors must be non-negative." }
    }

    /** Clamps server-suggested [serverPollIntervalMillis] (or [defaultPollMillis]) to `[minPollMillis, maxPollMillis]`. */
    fun effectivePollDelayMillis(serverPollIntervalMillis: Long?): Long =
        (serverPollIntervalMillis ?: defaultPollMillis).coerceIn(minPollMillis, maxPollMillis)

    companion object {
        const val DEFAULT_POLL_MILLIS: Long = 1_000L
        const val DEFAULT_MIN_POLL_MILLIS: Long = 100L
        const val DEFAULT_MAX_POLL_MILLIS: Long = 30_000L
        const val DEFAULT_MAX_WAIT_MILLIS: Long = 5 * 60 * 1_000L
        const val DEFAULT_MAX_CONSECUTIVE_ERRORS: Int = 3
    }
}

/** Action returned by an `onInputRequired` callback during [McpTaskManager.awaitCompletion]. */
sealed interface McpTaskInputAction {
    /** Input has been supplied (or handled); resume polling immediately. */
    data object Resume : McpTaskInputAction

    /** Pause awaiting and surface [McpTaskOutcome.InputRequired] to the caller. */
    data object Pause : McpTaskInputAction

    /** Cancel the remote task via `tasks/cancel`. */
    data class Cancel(val reason: String? = null) : McpTaskInputAction
}

/** Final or paused outcome returned by [McpTaskManager.awaitCompletion], [McpTaskManager.cancelTask], or recovery. */
sealed interface McpTaskOutcome {
    val state: McpTaskState

    data class Completed(
        override val state: McpTaskState.Completed,
        val resultPayload: JsonObject,
        val toolCallOutput: McpToolCallOutput? = null,
    ) : McpTaskOutcome

    data class InputRequired(
        override val state: McpTaskState.InputRequired,
    ) : McpTaskOutcome

    data class Failed(
        override val state: McpTaskState.Failed,
        val errorMessage: String = state.errorMessage,
        val errorCode: Int? = state.errorCode,
    ) : McpTaskOutcome

    data class Cancelled(
        override val state: McpTaskState.Cancelled,
        val reason: String? = state.reason,
    ) : McpTaskOutcome

    data class TimedOut(
        override val state: McpTaskState,
        val elapsedMillis: Long,
    ) : McpTaskOutcome
}

/** Per-task reconciliation status returned by [McpTaskManager.recoverPendingTasks]. */
sealed interface McpTaskRecoveryStatus {
    /** Task reached a terminal state while offline or during reconciliation. */
    data class Finalized(val outcome: McpTaskOutcome) : McpTaskRecoveryStatus

    /** Task is still active (`WORKING`) on the server and remains pending in the store. */
    data class StillActive(val state: McpTaskState.Active) : McpTaskRecoveryStatus

    /** Task is paused waiting for user input (`INPUT_REQUIRED`) on the server. */
    data class InputRequired(val state: McpTaskState.InputRequired) : McpTaskRecoveryStatus

    /** Server could not be reached or returned a transient/non-terminal error; task remains pending. */
    data class Unreachable(
        val state: McpTaskState,
        val errorMessage: String,
        val retryable: Boolean,
    ) : McpTaskRecoveryStatus
}

/** One persisted task reconciled during [McpTaskManager.recoverPendingTasks]. */
data class McpTaskRecoveredTask(
    val record: McpTaskRecord,
    val status: McpTaskRecoveryStatus,
) {
    val taskId: String get() = record.state.descriptor.taskId
    val serverId: String get() = record.state.descriptor.serverId
    val toolName: String? get() = record.metadata.toolName
    val threadId: String? get() = record.metadata.threadId
    val callId: String? get() = record.metadata.callId
}

/**
 * Coordinates durable lifecycle tracking, clamped polling, `notifications/tasks/status` instant wakeup,
 * `INPUT_REQUIRED` handling, cancellation, and post-restart recovery for `io.modelcontextprotocol/tasks`.
 */
class McpTaskManager(
    val store: McpTaskStore,
    private val wallClockMillis: () -> Long = { KitClock.currentTimeMillis() },
    private val monotonicMillis: () -> Long = { KitClock.monotonicMillis() },
) {
    private val waiterLock = KitReentrantLock()
    private val waiters = mutableMapOf<TaskStorageKey, MutableList<Channel<McpTaskDescriptor>>>()
    private val latestPushes = mutableMapOf<TaskStorageKey, McpTaskDescriptor>()

    /** Persists a newly accepted task atomically BEFORE any polling begins. */
    suspend fun trackAccepted(
        serverId: String,
        toolName: String,
        descriptor: McpTaskDescriptor,
        threadId: String? = null,
        callId: String? = null,
    ): McpTaskState {
        require(serverId.isNotBlank()) { "serverId must not be blank." }
        require(toolName.isNotBlank()) { "toolName must not be blank." }
        val normalized = normalizeServer(serverId, descriptor)
        val initialState = initialStateFor(normalized)
        val metadata = McpTaskMetadata(toolName = toolName, threadId = threadId, callId = callId)
        store.saveRecord(McpTaskRecord(state = initialState, metadata = metadata))
        return initialState
    }

    /** Convenience overload accepting an [McpCallOutcome.TaskAccepted] emitted by [cc.noharry.agent.mcp.McpClient]. */
    suspend fun trackAccepted(
        serverId: String,
        toolName: String,
        accepted: McpCallOutcome.TaskAccepted,
        threadId: String? = null,
        callId: String? = null,
    ): McpTaskState {
        val descriptor = parseAcceptedDescriptor(serverId, accepted)
        return trackAccepted(
            serverId = serverId,
            toolName = toolName,
            descriptor = descriptor,
            threadId = threadId,
            callId = callId,
        )
    }

    /**
     * Handles a server-pushed `notifications/tasks/status` descriptor, waking any active [awaitCompletion]
     * coroutine immediately without waiting for the remainder of its poll interval.
     */
    fun onStatusNotification(serverId: String, descriptor: McpTaskDescriptor) {
        val normalized = normalizeServer(serverId, descriptor)
        val key = TaskStorageKey(serverId, normalized.taskId)
        val activeChannels = waiterLock.withLock {
            val list = waiters[key]
            if (list.isNullOrEmpty()) {
                latestPushes[key] = normalized
                emptyList()
            } else {
                latestPushes.remove(key)
                list.toList()
            }
        }
        activeChannels.forEach { channel -> channel.trySend(normalized) }
    }

    /** Parses and dispatches an [McpServerNotification] if it is `notifications/tasks/status`. */
    fun onServerNotification(serverId: String, notification: McpServerNotification): McpTaskDescriptor? {
        val descriptor = McpTaskClient.parseStatusNotification(serverId, notification, wallClockMillis) ?: return null
        onStatusNotification(serverId, descriptor)
        return descriptor
    }

    /** Persists a status update to [store] and wakes any active waiter for that task. */
    suspend fun recordStatusUpdate(serverId: String, descriptor: McpTaskDescriptor): McpTaskState {
        val normalized = normalizeServer(serverId, descriptor)
        val state = initialStateFor(normalized)
        store.save(state)
        onStatusNotification(serverId, normalized)
        return state
    }

    /**
     * Polls and/or awaits status pushes for `(serverId, taskId)` until terminal completion, `INPUT_REQUIRED`
     * pause, [McpTaskPollPolicy.maxWaitMillis] timeout, or coroutine cancellation.
     */
    suspend fun awaitCompletion(
        serverId: String,
        taskId: String,
        rpc: McpTaskRpcTransport,
        pollPolicy: McpTaskPollPolicy = McpTaskPollPolicy(),
        onUpdate: (suspend (McpTaskState) -> Unit)? = null,
        onInputRequired: (suspend (McpTaskState.InputRequired) -> McpTaskInputAction)? = null,
    ): McpTaskOutcome {
        val existingRecord = store.getRecord(serverId, taskId)
        existingRecord?.state?.let { existing ->
            terminalOutcomeIfFinal(existing, existingRecord.metadata)?.let { return it }
        }
        val key = TaskStorageKey(serverId, taskId)
        val updates = registerWaiter(key)
        val stateHolder = StateHolder(existingRecord?.state ?: defaultActiveState(serverId, taskId))
        val startedAt = monotonicMillis()
        val client = McpTaskClient(serverId = serverId, rpc = rpc, nowMillis = wallClockMillis)
        return try {
            withTimeoutOrNull(pollPolicy.maxWaitMillis) {
                runAwaitLoop(
                    client = client,
                    serverId = serverId,
                    taskId = taskId,
                    rpc = rpc,
                    pollPolicy = pollPolicy,
                    updates = updates,
                    stateHolder = stateHolder,
                    onUpdate = onUpdate,
                    onInputRequired = onInputRequired,
                )
            } ?: McpTaskOutcome.TimedOut(
                state = stateHolder.state,
                elapsedMillis = maxOf(monotonicMillis() - startedAt, pollPolicy.maxWaitMillis),
            )
        } finally {
            unregisterWaiter(key, updates)
        }
    }

    /** Cancels `(serverId, taskId)` via `tasks/cancel`, persists the resulting terminal state, and returns its outcome. */
    suspend fun cancelTask(
        serverId: String,
        taskId: String,
        rpc: McpTaskRpcTransport,
        reason: String? = null,
        onUpdate: (suspend (McpTaskState) -> Unit)? = null,
    ): McpTaskOutcome {
        val client = McpTaskClient(serverId = serverId, rpc = rpc, nowMillis = wallClockMillis)
        val descriptor = client.cancelTask(taskId)
        return when (descriptor.status) {
            McpTaskStatus.CANCELLED -> persistCancelled(descriptor, reason ?: descriptor.statusMessage, onUpdate)
            McpTaskStatus.COMPLETED -> finalizeCompleted(client, serverId, descriptor, onUpdate)
            McpTaskStatus.FAILED -> persistFailed(descriptor, extractErrorMessage(descriptor), extractErrorCode(descriptor.raw), onUpdate)
            McpTaskStatus.WORKING, McpTaskStatus.INPUT_REQUIRED -> throw McpTaskProtocolException(
                message = "tasks/cancel returned non-terminal status '${descriptor.status.wireValue}'.",
                method = McpTaskExtension.METHOD_TASKS_CANCEL,
            )
        }
    }

    /**
     * Reloads all persisted non-terminal tasks for [serverId], reconciles live server status via `tasks/get`,
     * fetches `tasks/result` for tasks completed while offline, marks server-expired/not-found tasks cleanly
     * as terminal, and returns every reconciled task with its preserved metadata.
     */
    suspend fun recoverPendingTasks(
        serverId: String,
        rpc: McpTaskRpcTransport,
        onUpdate: (suspend (McpTaskState) -> Unit)? = null,
    ): List<McpTaskRecoveredTask> {
        val client = McpTaskClient(serverId = serverId, rpc = rpc, nowMillis = wallClockMillis)
        val pending = store.listPendingRecords(serverId)
        return pending.map { record ->
            reconcileSingleTask(client, serverId, record, onUpdate)
        }
    }

    private suspend fun runAwaitLoop(
        client: McpTaskClient,
        serverId: String,
        taskId: String,
        rpc: McpTaskRpcTransport,
        pollPolicy: McpTaskPollPolicy,
        updates: Channel<McpTaskDescriptor>,
        stateHolder: StateHolder,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
        onInputRequired: (suspend (McpTaskState.InputRequired) -> McpTaskInputAction)?,
    ): McpTaskOutcome {
        val loop = AwaitLoopContext(
            client = client,
            serverId = serverId,
            taskId = taskId,
            rpc = rpc,
            pollPolicy = pollPolicy,
            updates = updates,
            stateHolder = stateHolder,
            onUpdate = onUpdate,
            onInputRequired = onInputRequired,
        )
        var pendingDescriptor: McpTaskDescriptor? = updates.tryReceive().getOrNull()
        while (true) {
            val fetched: PollFetchResult = pendingDescriptor?.also { pendingDescriptor = null }
                ?.let(PollFetchResult::Descriptor)
                ?: fetchOrHandlePollError(loop)
            val descriptor = when (fetched) {
                is PollFetchResult.Outcome -> return fetched.outcome
                is PollFetchResult.RetryWithPush -> {
                    pendingDescriptor = fetched.pushed
                    continue
                }
                is PollFetchResult.Descriptor -> fetched.descriptor
            }
            loop.consecutiveTransportErrors = 0
            when (val step = handlePolledDescriptor(loop, descriptor)) {
                is LoopStep.Done -> return step.outcome
                is LoopStep.ContinueImmediately -> pendingDescriptor = step.pushed
                is LoopStep.WaitThenContinue -> {
                    pendingDescriptor = waitForPushOrDelay(updates, step.delayMillis)
                }
            }
        }
    }

    private suspend fun fetchOrHandlePollError(loop: AwaitLoopContext): PollFetchResult = try {
        PollFetchResult.Descriptor(loop.client.getTask(loop.taskId))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (rpcError: McpTaskRpcException) {
        handlePollRpcError(loop, rpcError)
    } catch (transportError: McpTaskTransportException) {
        handlePollTransportError(loop, transportError)
    }

    private suspend fun handlePollRpcError(
        loop: AwaitLoopContext,
        rpcError: McpTaskRpcException,
    ): PollFetchResult {
        if (rpcError.isTransientServerError) {
            if (++loop.consecutiveTransportErrors <= loop.pollPolicy.maxConsecutiveTransportErrors) {
                val delayMs = loop.pollPolicy.effectivePollDelayMillis(loop.stateHolder.state.descriptor.pollIntervalMillis)
                return PollFetchResult.RetryWithPush(waitForPushOrDelay(loop.updates, delayMs))
            }
            throw rpcError
        }
        if (rpcError.isTaskNotFound || rpcError.isTaskCancelled) {
            return PollFetchResult.Outcome(persistRpcError(loop.stateHolder.state.descriptor, rpcError, loop.onUpdate))
        }
        throw rpcError
    }

    private suspend fun handlePollTransportError(
        loop: AwaitLoopContext,
        transportError: McpTaskTransportException,
    ): PollFetchResult = when {
        transportError.isHttpGoneOrNotFound -> {
            val failed = persistHttpGoneFailure(loop.stateHolder.state.descriptor, transportError, loop.onUpdate)
            PollFetchResult.Outcome(failed)
        }
        transportError.retryable && ++loop.consecutiveTransportErrors <= loop.pollPolicy.maxConsecutiveTransportErrors -> {
            val delayMs = loop.pollPolicy.effectivePollDelayMillis(loop.stateHolder.state.descriptor.pollIntervalMillis)
            PollFetchResult.RetryWithPush(waitForPushOrDelay(loop.updates, delayMs))
        }
        else -> throw transportError
    }

    private suspend fun handlePolledDescriptor(
        loop: AwaitLoopContext,
        descriptor: McpTaskDescriptor,
    ): LoopStep = when (descriptor.status) {
        McpTaskStatus.COMPLETED -> LoopStep.Done(finalizeCompleted(loop.client, loop.serverId, descriptor, loop.onUpdate))
        McpTaskStatus.FAILED -> LoopStep.Done(
            persistFailed(descriptor, extractErrorMessage(descriptor), extractErrorCode(descriptor.raw), loop.onUpdate),
        )
        McpTaskStatus.CANCELLED -> LoopStep.Done(persistCancelled(descriptor, descriptor.statusMessage, loop.onUpdate))
        McpTaskStatus.INPUT_REQUIRED -> handleInputRequiredStep(loop, descriptor)
        McpTaskStatus.WORKING -> handleWorkingStep(loop, descriptor)
    }

    private suspend fun handleWorkingStep(loop: AwaitLoopContext, descriptor: McpTaskDescriptor): LoopStep {
        loop.lastHandledInputSignature = null
        val activeState = McpTaskState.Active(descriptor)
        store.save(activeState)
        loop.stateHolder.state = activeState
        loop.onUpdate?.invoke(activeState)
        loop.updates.tryReceive().getOrNull()?.let { return LoopStep.ContinueImmediately(it) }
        val delayMs = loop.pollPolicy.effectivePollDelayMillis(descriptor.pollIntervalMillis)
        return LoopStep.WaitThenContinue(delayMs)
    }

    private suspend fun handleInputRequiredStep(loop: AwaitLoopContext, descriptor: McpTaskDescriptor): LoopStep {
        val inputState = McpTaskState.InputRequired(descriptor, extractTaskInputRequest(descriptor.raw))
        store.save(inputState)
        loop.stateHolder.state = inputState
        loop.onUpdate?.invoke(inputState)
        val callback = loop.onInputRequired ?: return LoopStep.Done(McpTaskOutcome.InputRequired(inputState))
        val signature = inputSignature(inputState)
        if (signature == loop.lastHandledInputSignature) {
            val delayMs = loop.pollPolicy.effectivePollDelayMillis(descriptor.pollIntervalMillis)
            return LoopStep.WaitThenContinue(delayMs)
        }
        loop.lastHandledInputSignature = signature
        return when (val action = callback(inputState)) {
            McpTaskInputAction.Pause -> LoopStep.Done(McpTaskOutcome.InputRequired(inputState))
            is McpTaskInputAction.Cancel -> LoopStep.Done(
                cancelTask(loop.serverId, loop.taskId, loop.rpc, action.reason, loop.onUpdate),
            )
            McpTaskInputAction.Resume -> LoopStep.ContinueImmediately(loop.updates.tryReceive().getOrNull())
        }
    }

    private suspend fun reconcileSingleTask(
        client: McpTaskClient,
        serverId: String,
        record: McpTaskRecord,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskRecoveredTask {
        val taskId = record.state.descriptor.taskId
        return try {
            val live = client.getTask(taskId)
            reconcileLiveDescriptor(client, serverId, record, live, onUpdate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rpcError: McpTaskRpcException) {
            reconcileRpcError(serverId, record, rpcError, onUpdate)
        } catch (transportError: McpTaskTransportException) {
            if (transportError.isHttpGoneOrNotFound) {
                val outcome = persistHttpGoneFailure(record.state.descriptor, transportError, onUpdate)
                val updated = store.getRecord(serverId, taskId) ?: record.copy(state = outcome.state)
                McpTaskRecoveredTask(updated, McpTaskRecoveryStatus.Finalized(outcome))
            } else {
                McpTaskRecoveredTask(
                    record = record,
                    status = McpTaskRecoveryStatus.Unreachable(
                        state = record.state,
                        errorMessage = transportError.message,
                        retryable = transportError.retryable,
                    ),
                )
            }
        }
    }

    private suspend fun reconcileRpcError(
        serverId: String,
        record: McpTaskRecord,
        rpcError: McpTaskRpcException,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskRecoveredTask {
        if (rpcError.isTransientServerError) {
            return McpTaskRecoveredTask(
                record = record,
                status = McpTaskRecoveryStatus.Unreachable(
                    state = record.state,
                    errorMessage = rpcError.message,
                    retryable = true,
                ),
            )
        }
        if (rpcError.isTaskNotFound || rpcError.isTaskCancelled) {
            val taskId = record.state.descriptor.taskId
            val outcome = persistRpcError(record.state.descriptor, rpcError, onUpdate)
            val updated = store.getRecord(serverId, taskId) ?: record.copy(state = outcome.state)
            return McpTaskRecoveredTask(updated, McpTaskRecoveryStatus.Finalized(outcome))
        }
        return McpTaskRecoveredTask(
            record = record,
            status = McpTaskRecoveryStatus.Unreachable(
                state = record.state,
                errorMessage = rpcError.message,
                retryable = isRetryableRecoveryRpcError(rpcError),
            ),
        )
    }

    private suspend fun reconcileLiveDescriptor(
        client: McpTaskClient,
        serverId: String,
        record: McpTaskRecord,
        live: McpTaskDescriptor,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskRecoveredTask {
        val taskId = live.taskId
        val status: McpTaskRecoveryStatus = when (live.status) {
            McpTaskStatus.COMPLETED -> McpTaskRecoveryStatus.Finalized(finalizeCompleted(client, serverId, live, onUpdate))
            McpTaskStatus.FAILED -> McpTaskRecoveryStatus.Finalized(
                persistFailed(live, extractErrorMessage(live), extractErrorCode(live.raw), onUpdate),
            )
            McpTaskStatus.CANCELLED -> McpTaskRecoveryStatus.Finalized(persistCancelled(live, live.statusMessage, onUpdate))
            McpTaskStatus.INPUT_REQUIRED -> {
                val state = McpTaskState.InputRequired(live, extractTaskInputRequest(live.raw))
                store.save(state)
                onUpdate?.invoke(state)
                McpTaskRecoveryStatus.InputRequired(state)
            }
            McpTaskStatus.WORKING -> {
                val state = McpTaskState.Active(live)
                store.save(state)
                onUpdate?.invoke(state)
                McpTaskRecoveryStatus.StillActive(state)
            }
        }
        val updated = store.getRecord(serverId, taskId) ?: record
        return McpTaskRecoveredTask(updated, status)
    }

    private suspend fun finalizeCompleted(
        client: McpTaskClient,
        serverId: String,
        descriptor: McpTaskDescriptor,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskOutcome {
        val resultPayload = try {
            client.getTaskResult(descriptor.taskId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rpcError: McpTaskRpcException) {
            if (rpcError.isTransientTaskResultError()) throw rpcError
            return persistRpcError(descriptor, rpcError, onUpdate)
        }
        val completed = McpTaskState.Completed(descriptor = descriptor, result = resultPayload)
        store.save(completed)
        clearBufferedPush(descriptor.serverId, descriptor.taskId)
        val record = store.getRecord(serverId, descriptor.taskId)
        onUpdate?.invoke(completed)
        val toolName = record?.metadata?.toolName ?: DEFAULT_TOOL_NAME
        val parsed = McpTaskClient.parseTaskToolCallOutput(resultPayload, serverId = serverId, toolName = toolName)
        return McpTaskOutcome.Completed(state = completed, resultPayload = resultPayload, toolCallOutput = parsed)
    }

    private suspend fun persistFailed(
        descriptor: McpTaskDescriptor,
        errorMessage: String,
        errorCode: Int?,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskOutcome.Failed {
        val normalized = if (descriptor.status == McpTaskStatus.FAILED) {
            descriptor
        } else {
            descriptor.copy(status = McpTaskStatus.FAILED, statusMessage = errorMessage, lastUpdatedAtMillis = wallClockMillis())
        }
        val failed = McpTaskState.Failed(descriptor = normalized, errorMessage = errorMessage, errorCode = errorCode)
        store.save(failed)
        clearBufferedPush(normalized.serverId, normalized.taskId)
        onUpdate?.invoke(failed)
        return McpTaskOutcome.Failed(state = failed, errorMessage = errorMessage, errorCode = errorCode)
    }

    private suspend fun persistCancelled(
        descriptor: McpTaskDescriptor,
        reason: String?,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskOutcome.Cancelled {
        val normalized = if (descriptor.status == McpTaskStatus.CANCELLED) {
            descriptor
        } else {
            descriptor.copy(status = McpTaskStatus.CANCELLED, statusMessage = reason, lastUpdatedAtMillis = wallClockMillis())
        }
        val cancelled = McpTaskState.Cancelled(descriptor = normalized, reason = reason)
        store.save(cancelled)
        clearBufferedPush(normalized.serverId, normalized.taskId)
        onUpdate?.invoke(cancelled)
        return McpTaskOutcome.Cancelled(state = cancelled, reason = reason)
    }

    private suspend fun persistRpcError(
        descriptor: McpTaskDescriptor,
        error: McpTaskRpcException,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskOutcome = if (error.isTaskCancelled) {
        persistCancelled(descriptor, error.message, onUpdate)
    } else {
        persistFailed(descriptor, error.message, error.code, onUpdate)
    }

    private suspend fun persistHttpGoneFailure(
        descriptor: McpTaskDescriptor,
        error: McpTaskTransportException,
        onUpdate: (suspend (McpTaskState) -> Unit)?,
    ): McpTaskOutcome.Failed = persistFailed(descriptor, error.message, error.statusCode, onUpdate)

    private fun registerWaiter(key: TaskStorageKey): Channel<McpTaskDescriptor> {
        val channel = Channel<McpTaskDescriptor>(Channel.CONFLATED)
        waiterLock.withLock {
            waiters.getOrPut(key) { mutableListOf() }.add(channel)
            latestPushes.remove(key)?.let { buffered -> channel.trySend(buffered) }
        }
        return channel
    }

    private fun unregisterWaiter(key: TaskStorageKey, channel: Channel<McpTaskDescriptor>) {
        waiterLock.withLock {
            val list = waiters[key]
            if (list != null) {
                list.remove(channel)
                if (list.isEmpty()) waiters.remove(key)
            }
        }
        channel.close()
    }

    private fun clearBufferedPush(serverId: String, taskId: String) {
        waiterLock.withLock {
            latestPushes.remove(TaskStorageKey(serverId, taskId))
        }
    }

    private suspend fun waitForPushOrDelay(
        updates: Channel<McpTaskDescriptor>,
        delayMillis: Long,
    ): McpTaskDescriptor? {
        updates.tryReceive().getOrNull()?.let { return it }
        if (delayMillis <= 0L) {
            yield()
            return updates.tryReceive().getOrNull()
        }
        return withTimeoutOrNull(delayMillis) { updates.receive() }
    }

    private fun terminalOutcomeIfFinal(state: McpTaskState, metadata: McpTaskMetadata): McpTaskOutcome? = when (state) {
        is McpTaskState.Completed -> {
            val payload = (state.result as? JsonObject) ?: buildJsonObject { put("value", state.result) }
            val toolName = metadata.toolName ?: DEFAULT_TOOL_NAME
            val output = parseMcpToolCallOutput(
                result = state.result,
                meta = (state.result as? JsonObject)?.get("_meta") as? JsonObject,
                serverId = state.descriptor.serverId,
                toolName = toolName,
            )
            McpTaskOutcome.Completed(state = state, resultPayload = payload, toolCallOutput = output)
        }
        is McpTaskState.Failed -> McpTaskOutcome.Failed(state)
        is McpTaskState.Cancelled -> McpTaskOutcome.Cancelled(state)
        is McpTaskState.Active, is McpTaskState.InputRequired -> null
    }

    private fun initialStateFor(descriptor: McpTaskDescriptor): McpTaskState = when (descriptor.status) {
        McpTaskStatus.INPUT_REQUIRED -> McpTaskState.InputRequired(descriptor, extractTaskInputRequest(descriptor.raw))
        McpTaskStatus.FAILED -> McpTaskState.Failed(
            descriptor = descriptor,
            errorMessage = descriptor.statusMessage ?: "MCP task failed",
            errorCode = extractErrorCode(descriptor.raw),
        )
        McpTaskStatus.CANCELLED -> McpTaskState.Cancelled(descriptor = descriptor, reason = descriptor.statusMessage)
        McpTaskStatus.WORKING, McpTaskStatus.COMPLETED -> McpTaskState.Active(descriptor)
    }

    private fun parseAcceptedDescriptor(serverId: String, accepted: McpCallOutcome.TaskAccepted): McpTaskDescriptor = try {
        McpTaskClient.parseDescriptor(serverId = serverId, payload = accepted.raw, expectedTaskId = accepted.taskId, nowMillis = wallClockMillis)
    } catch (_: McpTaskProtocolException) {
        val now = wallClockMillis()
        McpTaskDescriptor(
            taskId = accepted.taskId,
            serverId = serverId,
            status = McpTaskStatus.fromWire(accepted.status),
            createdAtMillis = now,
            lastUpdatedAtMillis = now,
            pollIntervalMillis = accepted.pollAfterMs,
            raw = accepted.raw,
        )
    }

    private fun defaultActiveState(serverId: String, taskId: String): McpTaskState.Active {
        val now = wallClockMillis()
        return McpTaskState.Active(
            McpTaskDescriptor(
                taskId = taskId,
                serverId = serverId,
                status = McpTaskStatus.WORKING,
                createdAtMillis = now,
                lastUpdatedAtMillis = now,
            ),
        )
    }

    private fun normalizeServer(serverId: String, descriptor: McpTaskDescriptor): McpTaskDescriptor =
        if (descriptor.serverId == serverId) descriptor else descriptor.copy(serverId = serverId)

    private class StateHolder(var state: McpTaskState)

    private class AwaitLoopContext(
        val client: McpTaskClient,
        val serverId: String,
        val taskId: String,
        val rpc: McpTaskRpcTransport,
        val pollPolicy: McpTaskPollPolicy,
        val updates: Channel<McpTaskDescriptor>,
        val stateHolder: StateHolder,
        val onUpdate: (suspend (McpTaskState) -> Unit)?,
        val onInputRequired: (suspend (McpTaskState.InputRequired) -> McpTaskInputAction)?,
        var consecutiveTransportErrors: Int = 0,
        var lastHandledInputSignature: String? = null,
    )

    private sealed interface PollFetchResult {
        data class Descriptor(val descriptor: McpTaskDescriptor) : PollFetchResult
        data class Outcome(val outcome: McpTaskOutcome) : PollFetchResult
        data class RetryWithPush(val pushed: McpTaskDescriptor?) : PollFetchResult
    }

    private sealed interface LoopStep {
        data class Done(val outcome: McpTaskOutcome) : LoopStep
        data class ContinueImmediately(val pushed: McpTaskDescriptor?) : LoopStep
        data class WaitThenContinue(val delayMillis: Long) : LoopStep
    }

    private companion object {
        const val DEFAULT_TOOL_NAME = "task"
    }
}

private fun isRetryableRecoveryRpcError(error: McpTaskRpcException): Boolean =
    error.isTransientServerError || (error.code != JSON_RPC_INVALID_REQUEST && error.code != JSON_RPC_METHOD_NOT_FOUND)

private const val JSON_RPC_INVALID_REQUEST = -32600
private const val JSON_RPC_METHOD_NOT_FOUND = -32601

private fun inputSignature(state: McpTaskState.InputRequired): String =
    "${state.descriptor.lastUpdatedAtMillis}|${state.descriptor.statusMessage}|${state.prompt}"

private fun extractErrorMessage(descriptor: McpTaskDescriptor): String {
    descriptor.statusMessage?.takeIf(String::isNotBlank)?.let { return it }
    val errorObj = descriptor.raw["error"] as? JsonObject
    return errorObj?.stringField("message")?.takeIf(String::isNotBlank)
        ?: descriptor.raw.stringField("errorMessage")?.takeIf(String::isNotBlank)
        ?: "MCP task failed"
}

private fun extractErrorCode(raw: JsonObject): Int? {
    val errorObj = raw["error"] as? JsonObject
    return errorObj?.intField("code")
        ?: raw.intField("errorCode")
        ?: (raw["task"] as? JsonObject)?.intField("errorCode")
}
